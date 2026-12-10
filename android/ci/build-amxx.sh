#!/usr/bin/env bash
set -euo pipefail

SBIN=$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)
REPO_ROOT=$(cd "$SBIN/../.." && pwd)

SRC=$1
NDK=$2
OUT=$3
PLUGINS_SRC=${4:-}
ABI=${5:-arm64-v8a}
SELECTION=${6:-}

if [ -n "$SELECTION" ]; then
  NORMALIZED=""
  IFS=',' read -ra REQUESTED <<< "$(echo "$SELECTION" | tr '[:upper:]' '[:lower:]' | tr -d '[:space:]')"
  for item in "${REQUESTED[@]}"; do
    case "$item" in
      ''|all) continue ;;
      libmenu|menu) item=menu ;;
      libclient|client) item=client ;;
      libamxmodx|amxxmodx|core) item=amxxmodx ;;
      libmetadroid|metadroid|meta) item=metadroid ;;
      libcs|cs|regamedll|gamedll) item=regamedll ;;
      libyapb|yapb) item=yapb ;;
      libreapi|reapi) item=reapi ;;
      amxxpc|compiler) item=compiler ;;
      engine|fakemeta|fun|geoip|json|nvault|regex|sockets|sqlite|cstrike|csx|hamsandwich) item=modules ;;
    esac
    case ",$NORMALIZED," in
      *",$item,"*) ;;
      *) NORMALIZED=${NORMALIZED:+$NORMALIZED,}$item ;;
    esac
  done
  SELECTION=$NORMALIZED
fi

want() {
  local key=$1
  [ -z "$SELECTION" ] && return 0
  case ",$SELECTION," in
    *",$key,"*) return 0 ;;
  esac
  return 1
}

want_amxx() { want amxxmodx || want modules || want compiler || want plugins; }
want_regex() { want regex || want modules; }

echo "== lib selection: ${SELECTION:-all} =="

mkdir -p "$SRC" "$OUT/lib/$ABI" "$OUT/plugins"

fetch() {
  local name=$1 url=$2 recurse=${3:-}
  if [ ! -d "$SRC/$name/.git" ]; then
    echo "== fetching $name =="
    if [ "$recurse" = yes ]; then
      git clone -q --depth 1 --recurse-submodules --shallow-submodules "$url" "$SRC/$name"
    else
      git clone -q --depth 1 "$url" "$SRC/$name"
    fi
    if [ -f "$SRC/$name/.gitmodules" ] && [ "$recurse" != yes ]; then
      true # extra submodules (eg. hlsdk vgui_support) are not needed
    fi
  fi
}

if want reapi || want modules; then
  fetch reapi "https://github.com/rehlds/ReAPI.git" yes
fi

if want_amxx; then
  AMXX_REF=nexora
  if [ "$ABI" = "arm64-v8a" ]; then
    AMXX_REF=nexora-cell64
  fi
  echo "== amxmodx: $AMXX_REF =="
  git -C "$REPO_ROOT/3rdparty/amxmodx" fetch -q --depth 1 origin \
    "+refs/heads/$AMXX_REF:refs/remotes/origin/$AMXX_REF"
  git -C "$REPO_ROOT/3rdparty/amxmodx" checkout -q -B "$AMXX_REF" "refs/remotes/origin/$AMXX_REF"
  git -C "$REPO_ROOT/3rdparty/amxmodx" submodule update --init --recursive --depth 1 2>&1 | tail -2 || true
fi


HOST=$(uname -s | tr 'A-Z' 'a-z')
if [ "$HOST" = darwin ]; then HOST=mac; fi

TC=$NDK/toolchains/llvm/prebuilt/$HOST-x86_64/bin
case "$ABI" in
  arm64-v8a)
    TARGET=aarch64-linux-android24
    SYSROOT_ARCH=aarch64-linux-android
    PCRE_HOST=aarch64-linux-android
    RUNTIME_SUFFIX=arm64
    MOD_SUFFIX=amd64
    CELL=64
    ;;
  armeabi-v7a)
    TARGET=armv7a-linux-androideabi24
    SYSROOT_ARCH=arm-linux-androideabi
    PCRE_HOST=arm-linux-androideabi
    RUNTIME_SUFFIX=armv7l
    MOD_SUFFIX=arm
    CELL=32
    ;;
  *)
    echo "unsupported ABI: $ABI (expected arm64-v8a or armeabi-v7a)" >&2
    exit 1
    ;;
esac
CC=$TC/$TARGET-clang
CXX=$TC/$TARGET-clang++
HOSTCC=${HOSTCC:-gcc}
HOSTCXX=${HOSTCXX:-g++}
SYSROOT_LIB=$NDK/toolchains/llvm/prebuilt/$HOST-x86_64/sysroot/usr/lib/$SYSROOT_ARCH

AMXX=$REPO_ROOT/3rdparty/amxmodx
HLSDK=$REPO_ROOT/3rdparty/hlsdk
YAPB=$REPO_ROOT/3rdparty/yapb
METAMOD_R=$REPO_ROOT/3rdparty/metadroid

SCRIPT_FOLDER="${SCRIPT_FOLDER:-$AMXX/scripting}"
LOGS_DIR="$SCRIPT_FOLDER/logs"
COMPILER_LOG="$LOGS_DIR/compiler.log"
ERROR_LOG="$LOGS_DIR/error.log"

if want_amxx && [ -f "$AMXX/modules/hamsandwich/Trampolines.h" ]; then
  TH="$AMXX/modules/hamsandwich/Trampolines.h"
  if ! grep -q 'intptr_t' "$TH"; then
    echo "   patching Trampolines.h for 64-bit pointer cast"
    python3 -c "
import sys
p = sys.argv[1]
d = open(p).read()
d = d.replace('reinterpret_cast<int>(extraptr)', 'reinterpret_cast<intptr_t>(extraptr)')
open(p,'w').write(d)
print('   Trampolines.h patched for ARM64')
" "$TH"
  else
    echo "   Trampolines.h already patched"
  fi
fi

DEFS=(
  -Dstricmp=strcasecmp
  -Dstrnicmp=strncasecmp
  -DAMX_NOPROPLIST
  -DPAWN_CELL_SIZE=$CELL
  -DAMXX_USE_VERSIONLIB
  -DHAVE_STDINT_H
  -DHAVE_I64
  -D_snprintf=snprintf
  -D__BYTE_ORDER=__LITTLE_ENDIAN
  -D_GNU_SOURCE
)
FLAGS=(
  -fPIC -O2 -g -fno-strict-aliasing -Wall -Wno-uninitialized -Wno-unused
  -Wno-switch -Wno-format -Wno-format-security -fsigned-char -fvisibility=hidden
)
CXXFLAGS=(
  -Wno-narrowing -Wno-invalid-offsetof -std=c++14 -fvisibility-inlines-hidden
  -Wno-delete-non-virtual-dtor -Wno-implicit-exception-spec-mismatch
  -Wno-tautological-compare -Wno-deprecated-register -fno-exceptions -fno-rtti
)
INC=(
  -I"$AMXX/public" -I"$AMXX/public/sdk" -I"$AMXX/public/amtl"
  -I"$AMXX/public/memtools" -I"$AMXX/public/resdk"
  -I"$AMXX/third_party" -I"$AMXX/third_party/hashing" -I"$AMXX/third_party/zlib"
  -I"$AMXX/third_party/sqlite"   -I"$AMXX/third_party/utf8rewind"
  -I"$AMXX/amxmodx"
  -I"$METAMOD_R/metamod/src"
  -I"$HLSDK/common" -I"$HLSDK/dlls" -I"$HLSDK/engine"
  -I"$HLSDK/game_shared" -I"$HLSDK/public" -I"$HLSDK/pm_shared"
)

TMP=$(mktemp -d)
trap 'rm -rf "$TMP"' EXIT
cmd_shim="$TMP/assert_shim.o"
"$CC" -O2 -fPIC -c "$SBIN/assert_shim.c" -o "$cmd_shim"
if [ -n "${CCACHE:-}" ] && command -v "$CCACHE" >/dev/null 2>&1; then
  mkdir -p "$TMP/ccache-wrap"
  printf '#!/bin/sh\nexec "%s" "$REAL_CC" "$@"\n' "$CCACHE" > "$TMP/ccache-wrap/cc"
  printf '#!/bin/sh\nexec "%s" "$REAL_CXX" "$@"\n' "$CCACHE" > "$TMP/ccache-wrap/cxx"
  chmod +x "$TMP/ccache-wrap/cc" "$TMP/ccache-wrap/cxx"
  export REAL_CC=$CC REAL_CXX=$CXX
  CC=$TMP/ccache-wrap/cc
  CXX=$TMP/ccache-wrap/cxx
  echo "   ccache enabled via $CCACHE"
fi

compile_one() {
  local stage="$1" file="$2" extra_inc="$3" extra_defs="$4"
  local base obj
  base=$(basename "$file")
  obj="$TMP/$stage/$base.o"
  mkdir -p "$(dirname "$obj")"
  if [[ "$file" == *.c ]]; then
    "$CC" "${FLAGS[@]}" "${INC[@]}" $extra_inc "${DEFS[@]}" $extra_defs -c "$file" -o "$obj"
  else
    "$CXX" "${FLAGS[@]}" "${CXXFLAGS[@]}" "${INC[@]}" $extra_inc "${DEFS[@]}" $extra_defs -c "$file" -o "$obj"
  fi
}

relink() {
  local out="$1"; shift
  "$CXX" -fPIC -O2 -shared -nostdlib++ -o "$out" "$@" "$cmd_shim" \
    -Wl,--wrap=__assert2 -Wl,--wrap=__assert_fail \
    -Wl,-z,max-page-size=16384 \
    -Wl,--whole-archive "$SYSROOT_LIB/libc++_static.a" -Wl,--no-whole-archive \
    "$SYSROOT_LIB/libc++abi.a" -ldl -lm -pthread
}

if want amxxmodx; then
echo "== building core =="

NATIVES_FILE="$AMXX/amxmodx/natives-android.c"
if [ "$ABI" = arm64-v8a ]; then
cat > "$NATIVES_FILE" << 'NATIVES_EOF'
#include <stdint.h>
#include <string.h>

static void *g_gate = 0;

void amxx_DynaInit(void *ptr) {
    g_gate = ptr;
}

int amxx_DynaCodesize(void) {
    return 52;
}

typedef int (*dyna_cb_t)(int, void*, void*);

/* ARM64 trampoline (52 bytes):
 *   stp  x29, x30, [sp, #-16]!
 *   mov  x29, sp
 *   mov  x2, x1          ; params -> arg3
 *   mov  x1, x0          ; amx    -> arg2
 *   movz x0,  #id_lo16   ; patched
 *   movk x0,  #id_hi16, lsl #16
 *   movz x16, #cb_lo16   ; patched
 *   movk x16, #cb_16,  lsl #16
 *   movk x16, #cb_32,  lsl #32
 *   movk x16, #cb_48,  lsl #48
 *   blr  x16
 *   ldp  x29, x30, [sp], #16
 *   ret
 */
static const uint32_t tpl[] = {
    0xA9BE7BFD,  /* stp x29,x30,[sp,#-16]!  */
    0x910003FD,  /* mov x29, sp             */
    0xAA0103E2,  /* mov x2, x1              */
    0xAA0003E1,  /* mov x1, x0              */
    0xD2800000,  /* movz x0, #0   (id lo)   */
    0xF2A00000,  /* movk  x0, #0, lsl#16    */
    0xD2800010,  /* movz x16, #0  (cb lo)   */
    0xF2A00010,  /* movk x16,#0, lsl#16     */
    0xF2C00010,  /* movk x16,#0, lsl#32     */
    0xF2E00010,  /* movk x16,#0, lsl#48     */
    0xD63F0200,  /* blr  x16                */
    0xA8C27BFD,  /* ldp x29,x30,[sp],#16    */
    0xD65F03C0,  /* ret                     */
};

void amxx_DynaMake(char *buf, int id) {
    uint32_t code[13];
    memcpy(code, tpl, sizeof(code));
    uintptr_t cb = (uintptr_t)g_gate;
    code[4] |= ((uint32_t)(id & 0xFFFF)) << 5;
    code[5] |= ((uint32_t)((id >> 16) & 0xFFFF)) << 5;
    code[6]  |= ((uint32_t)(cb & 0xFFFF)) << 5;
    code[7]  |= ((uint32_t)((cb >> 16) & 0xFFFF)) << 5;
    code[8]  |= ((uint32_t)((cb >> 32) & 0xFFFF)) << 5;
    code[9]  |= ((uint32_t)((cb >> 48) & 0xFFFF)) << 5;
    memcpy(buf, code, sizeof(code));
    /* ARM64 has a non-coherent instruction cache: flush it, otherwise the
     * CPU may execute stale cache lines (SIGILL) instead of this code. */
    __builtin___clear_cache(buf, buf + sizeof(code));
}

int amxx_CpuSupport(void) {
    return 1;
}
NATIVES_EOF
else
cat > "$NATIVES_FILE" << 'NATIVES_EOF'
#include <stdint.h>
#include <string.h>

static void *g_gate = 0;

void amxx_DynaInit(void *ptr) {
    g_gate = ptr;
}

int amxx_DynaCodesize(void) {
    return 52;
}

/* ARM (A32) trampoline (13 words = 52 bytes, same size as the arm64 one so
 * DynaCodesize stays single-valued). Executed from a Thumb-2 caller via
 * interworking (trampoline address is even -> ARM state):
 *   push {r7, lr}
 *   add  r7, sp, #0
 *   mov  r2, r1            ; params -> arg3
 *   mov  r1, r0            ; amx    -> arg2
 *   movw r0,  #id_lo16     ; patched
 *   movt r0,  #id_hi16
 *   movw r3,  #cb_lo16     ; patched
 *   movt r3,  #cb_hi16
 *   blx  r3                ; gate(id, amx, params)
 *   pop  {r7, pc}
 *   nop x3 (pad to 52 bytes)
 */
static const uint32_t tpl[] = {
    0xE92D4080,  /* push {r7, lr}     */
    0xE28D7000,  /* add  r7, sp, #0   */
    0xE1A02001,  /* mov  r2, r1       */
    0xE1A01000,  /* mov  r1, r0       */
    0xE3000000,  /* movw r0, #0 (id lo) */
    0xE3400000,  /* movt r0, #0 (id hi) */
    0xE3030000,  /* movw r3, #0 (cb lo) */
    0xE3430000,  /* movt r3, #0 (cb hi) */
    0xE12FFF33,  /* blx  r3           */
    0xE8BD8080,  /* pop  {r7, pc}     */
    0xE320F000,  /* nop               */
    0xE320F000,  /* nop               */
    0xE320F000,  /* nop               */
};

/* movw/movt imm16 -> opcode bits [19:16]=imm4, [11:0]=imm12. */
static inline uint32_t movimm(uint32_t opcode, uint32_t imm) {
    return opcode | ((imm & 0xF000u) << 4) | (imm & 0x0FFFu);
}

void amxx_DynaMake(char *buf, int id) {
    uint32_t code[13];
    memcpy(code, tpl, sizeof(code));
    uintptr_t cb = (uintptr_t)g_gate;
    code[4] = movimm(0xE3000000, (uint32_t)(id & 0xFFFF));
    code[5] = movimm(0xE3400000, (uint32_t)((id >> 16) & 0xFFFF));
    code[6] = movimm(0xE3030000, (uint32_t)(cb & 0xFFFF));
    code[7] = movimm(0xE3430000, (uint32_t)((cb >> 16) & 0xFFFF));
    memcpy(buf, code, sizeof(code));
    __builtin___clear_cache(buf, buf + sizeof(code));
}

int amxx_CpuSupport(void) {
    return 1;
}
NATIVES_EOF
fi
echo "   created natives-android.c ($ABI)"

for f in "$AMXX/amxmodx"/*.c "$AMXX/amxmodx"/*.cpp; do
  [ -e "$f" ] || continue
  compile_one core "$f" "" ""
done
compile_one core "$AMXX/public/memtools/MemoryUtils.cpp" "" ""
compile_one core "$AMXX/public/memtools/CDetour/detours.cpp" "" ""
compile_one core "$AMXX/public/memtools/CDetour/asm/asm.c" "" ""
compile_one core "$AMXX/public/resdk/mod_rehlds_api.cpp" "" ""
for f in "$AMXX/third_party/hashing/"*.cpp "$AMXX/third_party/hashing/hashers/"*.cpp; do
  [ -e "$f" ] || continue
  compile_one core "$f" "" ""
done
for f in "$AMXX/third_party/zlib/"*.c; do
  [ -e "$f" ] || continue
  compile_one core "$f" "" ""
done
for f in "$AMXX/third_party/utf8rewind/"*.c "$AMXX/third_party/utf8rewind/internal/"*.c; do
  [ -e "$f" ] || continue
  compile_one core "$f" "" ""
done

relink "$OUT/lib/$ABI/libamxmodx.so" "$TMP"/core/*.o
echo "   core -> $(ls -l "$OUT/lib/$ABI/libamxmodx.so" | awk '{print $5}') bytes"
fi

if want_regex; then
PCRE_VER=8.45
if [[ ! -f "$TMP/libpcre.a" ]]; then
  echo "== building pcre $PCRE_VER ($ABI) =="
  curl -fsSL "https://downloads.sourceforge.net/project/pcre/pcre/$PCRE_VER/pcre-$PCRE_VER.tar.gz" -o "$TMP/pcre.tar.gz"
  tar -xzf "$TMP/pcre.tar.gz" -C "$TMP"
  (
    cd "$TMP/pcre-$PCRE_VER"
    CC="$CC" CXX="$CXX" CFLAGS="-O2 -fPIC" CXXFLAGS="-O2 -fPIC" \
      ./configure --host=$PCRE_HOST --disable-shared --enable-static \
      --enable-utf8 --enable-unicode-properties --disable-cpp --prefix="$TMP/pcre-inst" \
      >/dev/null
    make -j"$(nproc)" >/dev/null
    make install >/dev/null
  )
fi
PCRE_A="$TMP/pcre-inst/lib/libpcre.a"
fi

if want metadroid; then
echo "== building metadroid ($ABI) =="
MMBUILD=$TMP/metadroid-build
cmake -S "$METAMOD_R" -B "$MMBUILD" \
  -GNinja \
  -DCMAKE_TOOLCHAIN_FILE="$NDK/build/cmake/android.toolchain.cmake" \
  -DANDROID_ABI=$ABI \
  -DANDROID_PLATFORM=android-24 \
  -DANDROID_STL=c++_static \
  -DCMAKE_BUILD_TYPE=Release
cmake --build "$MMBUILD" -j"$(nproc)"
if [ "$ABI" = "arm64-v8a" ]; then
  MM_SO=$(find "$MMBUILD" -name "libmetadroid_android_arm64.so" | head -1)
else
  MM_SO=$(find "$MMBUILD" -name "libmetadroid_android_armv7l.so" | head -1)
fi
if [ -n "$MM_SO" ]; then
  cp "$MM_SO" "$OUT/lib/$ABI/libmetadroid.so"
  echo "   metadroid -> $(ls -l "$OUT/lib/$ABI/libmetadroid.so" | awk '{print $5}') bytes"
else
  echo "WARN: metadroid lib not found, skipping"
fi
fi

build_module() {
  local name="$1" modsub="$2" extra_inc="$3" extra_defs="$4"
  shift 4
  if ! want "$name" && ! want modules; then
    echo "   skipping module $name"
    return 0
  fi
  echo "== building module $name =="
  local M="$AMXX/modules/$modsub"
  local MOD_INC="-I$M"
  for f in "$@"; do
    if [[ "$f" == /* ]]; then
      compile_one "mod-$name" "$f" "$MOD_INC $extra_inc" "$extra_defs"
    else
      compile_one "mod-$name" "$M/$f" "$MOD_INC $extra_inc" "$extra_defs"
    fi
  done
  relink "$OUT/lib/$ABI/lib$name"_amxx_$MOD_SUFFIX.so "$TMP/mod-$name"/*.o
  echo "   $name -> $(ls -l "$OUT/lib/$ABI/lib$name"_amxx_$MOD_SUFFIX.so | awk '{print $5}') bytes"
}

P="$AMXX/public"
SDK="$AMXX/public/sdk"

# Fakemeta/Hamsandwich pdata natives take 32-bit-layout offsets from
# plugins (int/float in int units, others in raw bytes). On this 64-bit
# gamedll raw offsets land on wrong CBasePlayer fields (ZP infection
# writes corrupt m_pTank.m_edict and crash libcs in PostThink).
# Translate player pdata offsets through measured 32/64-bit field
# boundaries (libcs DWARF via gamedata-offsets.py measure-all).
python3 -c "
import os, sys
amxx = sys.argv[1]
HELPER = '''
// 32-bit -> 64-bit CBasePlayer pdata offset boundaries, measured from
// libcs DWARF (pdata-layout.arm32/arm64.txt via gamedata-offsets.py
// measure-all, classes flattened along the inheritance chain).
// kPdata64[i] is the arm64 byte offset of the field starting at
// kPdata32[i] in the 32-bit layout. Regenerate when libcs layout changes.
static const short kPdata32[] = {
	0, 4, 8, 12, 16, 24, 32, 40, 48, 52,
	56, 60, 64, 68, 72, 76, 80, 84, 88, 92,
	96, 100, 104, 108, 112, 116, 120, 124, 128, 132,
	136, 140, 144, 148, 152, 156, 160, 164, 168, 172,
	176, 180, 184, 188, 192, 196, 200, 204, 208, 220,
	232, 244, 256, 260, 264, 272, 280, 292, 304, 308,
	312, 316, 320, 324, 328, 336, 340, 344, 348, 352,
	356, 364, 372, 376, 380, 392, 404, 408, 412, 420,
	424, 428, 432, 436, 440, 444, 448, 452, 456, 460,
	464, 468, 472, 476, 480, 484, 488, 492, 496, 500,
	501, 504, 508, 512, 516, 520, 521, 524, 528, 532,
	536, 537, 540, 780, 784, 788, 792, 793, 794, 795,
	796, 808, 812, 836, 840, 844, 848, 852, 856, 857,
	860, 864, 876, 880, 884, 888, 892, 896, 900, 904,
	908, 909, 910, 912, 916, 917, 949, 952, 956, 964,
	968, 972, 976, 980, 984, 988, 992, 996, 1000, 1004,
	1008, 1012, 1016, 1020, 1024, 1028, 1044, 1048, 1052, 1056,
	1060, 1064, 1068, 1072, 1076, 1080, 1096, 1100, 1228, 1356,
	1360, 1364, 1368, 1372, 1376, 1380, 1397, 1400, 1404, 1408,
	1412, 1416, 1420, 1424, 1428, 1436, 1440, 1444, 1448, 1452,
	1456, 1460, 1464, 1468, 1472, 1476, 1480, 1484, 1488, 1512,
	1516, 1520, 1524, 1652, 1780, 1792, 1796, 1800, 1816, 1820,
	1824, 1952, 1956, 1960, 1964, 1968, 1984, 1988, 2020, 2024,
	2028, 2032, 2044, 2048, 2052, 2056, 2060, 2061, 2062, 2063,
	2064, 2068, 2072, 2076, 2080, 2084, 2088, 2092, 2096, 2100,
	2356, 2360, 2400, 2404, 2408, 2440, 2444, 2448, 2449, 2452,
	2456, 2460, 2464, 2468, 2500, 2504, 2508,
};
static const short kPdata64[] = {
	0, 8, 16, 24, 32, 48, 64, 80, 96, 104,
	108, 112, 116, 120, 124, 128, 132, 136, 140, 144,
	148, 152, 156, 160, 164, 168, 172, 176, 180, 184,
	188, 192, 196, 200, 204, 208, 212, 216, 220, 224,
	228, 232, 236, 240, 244, 248, 252, 256, 260, 272,
	284, 296, 308, 312, 320, 336, 352, 364, 376, 380,
	384, 388, 392, 396, 400, 408, 412, 416, 420, 424,
	432, 448, 464, 468, 472, 484, 496, 500, 504, 520,
	524, 528, 532, 536, 540, 544, 548, 552, 556, 560,
	564, 568, 572, 576, 580, 584, 588, 592, 596, 600,
	601, 604, 608, 616, 620, 624, 625, 628, 632, 636,
	640, 641, 644, 884, 888, 892, 896, 897, 898, 899,
	900, 912, 920, 960, 964, 968, 976, 984, 988, 989,
	992, 996, 1008, 1012, 1016, 1020, 1024, 1028, 1032, 1036,
	1040, 1041, 1042, 1044, 1048, 1049, 1081, 1084, 1088, 1096,
	1104, 1108, 1112, 1116, 1120, 1124, 1128, 1132, 1136, 1140,
	1144, 1152, 1160, 1164, 1168, 1172, 1188, 1192, 1196, 1200,
	1204, 1208, 1212, 1216, 1220, 1224, 1240, 1244, 1372, 1500,
	1504, 1508, 1512, 1516, 1520, 1524, 1541, 1544, 1548, 1552,
	1556, 1560, 1564, 1568, 1576, 1592, 1596, 1600, 1604, 1608,
	1612, 1616, 1620, 1624, 1628, 1632, 1636, 1640, 1648, 1696,
	1704, 1712, 1720, 1848, 1976, 1988, 1992, 1996, 2012, 2016,
	2020, 2148, 2152, 2156, 2160, 2164, 2180, 2184, 2216, 2220,
	2224, 2228, 2240, 2244, 2248, 2252, 2256, 2257, 2258, 2259,
	2260, 2264, 2268, 2272, 2276, 2280, 2284, 2288, 2292, 2296,
	2552, 2560, 2600, 2604, 2608, 2640, 2644, 2648, 2649, 2652,
	2656, 2660, 2664, 2668, 2700, 2704, 2708,
};

static int TranslatePdataOffset(int index, int byte32)
{
	if (byte32 < 0 || index <= 0 || index > gpGlobals->maxClients)
		return byte32;

	int lo = 0, hi = (int)(sizeof(kPdata32) / sizeof(kPdata32[0])) - 1, idx = -1;
	while (lo <= hi)
	{
		int mid = (lo + hi) / 2;
		if (kPdata32[mid] <= byte32)
		{
			idx = mid;
			lo = mid + 1;
		}
		else
		{
			hi = mid - 1;
		}
	}
	if (idx < 0)
		return byte32;

	int result = (int)kPdata64[idx] + (byte32 - (int)kPdata32[idx]);
	if (result < 0 || result > 8192)
		return byte32;
	return result;
}
'''

def patch(path, anchor, pairs):
    d = open(path).read()
    orig = d
    if 'TranslatePdataOffset' in d:
        return
    if anchor in d:
        d = d.replace(anchor, HELPER + anchor, 1)
    for old, new in pairs:
        if old in d:
            d = d.replace(old, new)
    if d == orig and 'TranslatePdataOffset' not in d:
        sys.exit('ERROR: pdata patch anchor not found in ' + path)
    if d != orig:
        open(path, 'w').write(d)
        print('   patched %s pdata offset translation' % os.path.basename(os.path.dirname(path)))

patch(os.path.join(amxx, 'modules', 'fakemeta', 'pdata.cpp'),
      'static cell AMX_NATIVE_CALL set_pdata_int',
      [(', iOffset * 4)', ', TranslatePdataOffset(index, iOffset * 4))'),
       (', iOffset * 4,', ', TranslatePdataOffset(index, iOffset * 4),'),
       ('get_pdata<int>(TypeConversion.id_to_edict(index), offset + 4)',
        'get_pdata<int>(TypeConversion.id_to_edict(index), TranslatePdataOffset(index, offset) + (int)sizeof(void *))'),
       ('set_pdata<int>(TypeConversion.id_to_edict(index), offset +  4, pEntity->serialnumber)',
        'set_pdata<int>(TypeConversion.id_to_edict(index), TranslatePdataOffset(index, offset) + (int)sizeof(void *), pEntity->serialnumber)'),
       ('(pEdict, iOffset)', '(pEdict, TranslatePdataOffset(index, iOffset))'),
       ('(pEdict, iOffset, szData)', '(pEdict, TranslatePdataOffset(index, iOffset), szData)'),
       ('(TypeConversion.id_to_edict(index), iOffset)', '(TypeConversion.id_to_edict(index), TranslatePdataOffset(index, iOffset))'),
       ('(TypeConversion.id_to_edict(index), offset)', '(TypeConversion.id_to_edict(index), TranslatePdataOffset(index, offset))'),
       ('(TypeConversion.id_to_edict(index), offset,', '(TypeConversion.id_to_edict(index), TranslatePdataOffset(index, offset),')])

patch(os.path.join(amxx, 'modules', 'hamsandwich', 'pdata.cpp'),
      'static cell AMX_NATIVE_CALL get_pdata_cbase_safe',
      [('iOffset * 4', 'TranslatePdataOffset(index, iOffset * 4)')])
" "$AMXX"

build_module engine engine "" "" \
  "$SDK/amxxmodule.cpp" "amxxapi.cpp" "engine.cpp" "entity.cpp" "globals.cpp" \
  "forwards.cpp" "$P/memtools/MemoryUtils.cpp" "$P/memtools/CDetour/detours.cpp" \
  "$P/memtools/CDetour/asm/asm.c"

build_module fakemeta fakemeta "" "" \
  "$SDK/amxxmodule.cpp" "$P/memtools/MemoryUtils.cpp" "$P/resdk/mod_regamedll_api.cpp" \
  "dllfunc.cpp" "engfunc.cpp" "fakemeta_amxx.cpp" "pdata.cpp" "pdata_entities.cpp" \
  "pdata_gamerules.cpp" "forward.cpp" "fm_tr.cpp" "pev.cpp" "glb.cpp" "fm_tr2.cpp" "misc.cpp"

build_module fun fun "" "" \
  "$SDK/amxxmodule.cpp" "$P/memtools/MemoryUtils.cpp" "fun.cpp"

build_module geoip geoip \
  "-I$AMXX/amxmodx -I$AMXX/third_party/libmaxminddb" "" \
  "$SDK/amxxmodule.cpp" "$AMXX/third_party/libmaxminddb/data-pool.c" \
  "$AMXX/third_party/libmaxminddb/maxminddb.c" "geoip_main.cpp" "geoip_natives.cpp" \
  "geoip_util.cpp"

build_module json json "-I$AMXX/third_party/parson" "" \
  "$SDK/amxxmodule.cpp" "$AMXX/third_party/parson/parson.c" "JsonMngr.cpp" "JsonNatives.cpp"

build_module nvault nvault "" "" \
  "$SDK/amxxmodule.cpp" "amxxapi.cpp" "Binary.cpp" "Journal.cpp" "NVault.cpp"

build_module regex regex "" "-DPCRE_STATIC" \
  "$SDK/amxxmodule.cpp" "module.cpp" "CRegEx.cpp" "utils.cpp"

build_module sockets sockets "" "" \
  "$SDK/amxxmodule.cpp" "sockets.cpp"

build_module sqlite sqlite \
  "-I$AMXX/modules/sqlite/sqlitepp -I$AMXX/modules/sqlite/thread -I$AMXX/third_party/sqlite" \
  "-DSM_DEFAULT_THREADER" \
  "basic_sql.cpp" "handles.cpp" "module.cpp" "threading.cpp" "$SDK/amxxmodule.cpp" \
  "oldcompat_sql.cpp" "thread/BaseWorker.cpp" "thread/ThreadWorker.cpp" \
  "sqlitepp/SqliteQuery.cpp" "sqlitepp/SqliteResultSet.cpp" \
  "sqlitepp/SqliteDatabase.cpp" "sqlitepp/SqliteDriver.cpp" \
  "$AMXX/third_party/sqlite/sqlite3.c"

build_module cstrike cstrike/cstrike "" "" \
  "$SDK/amxxmodule.cpp" "CstrikeMain.cpp" "CstrikePlayer.cpp" "CstrikeNatives.cpp" \
  "CstrikeHacks.cpp" "CstrikeUtils.cpp" "CstrikeUserMessages.cpp" "CstrikeItemsInfos.cpp" \
  "$P/memtools/MemoryUtils.cpp" "$P/memtools/CDetour/detours.cpp" \
  "$P/memtools/CDetour/asm/asm.c" "$P/resdk/mod_rehlds_api.cpp" "$P/resdk/mod_regamedll_api.cpp"

build_module csx cstrike/csx "" "" \
  "$SDK/amxxmodule.cpp" "CRank.cpp" "CMisc.cpp" "meta_api.cpp" "rank.cpp" "usermsg.cpp"

build_module hamsandwich hamsandwich "" "-DHAVE_STDINT_H" \
  "$SDK/amxxmodule.cpp" "$P/memtools/MemoryUtils.cpp" \
  "amxx_api.cpp" "config_parser.cpp" "hook_callbacks.cpp" "hook_native.cpp" \
  "srvcmd.cpp" "call_funcs.cpp" "hook_create.cpp" "DataHandler.cpp" \
  "pdata.cpp" "hook_specialbot.cpp"

if want_regex; then
"$CXX" -fPIC -O2 -shared -nostdlib++ -o "$OUT/lib/$ABI/libregex_amxx_$MOD_SUFFIX.so" \
  "$TMP"/mod-regex/*.o "$cmd_shim" "$PCRE_A" \
  -Wl,--wrap=__assert2 -Wl,--wrap=__assert_fail \
  -Wl,--whole-archive "$SYSROOT_LIB/libc++_static.a" -Wl,--no-whole-archive \
  "$SYSROOT_LIB/libc++abi.a" -ldl -lm -pthread
fi

if want reapi || want modules; then
echo "== building reapi module =="
REAPI="$SRC/reapi/reapi"
mkdir -p "$TMP/mod-reapi"
if [ -f "$REAPI/include/cssdk/engine/osconfig.h" ]; then
  python3 -c "
p='$REAPI/include/cssdk/engine/osconfig.h'
d=open(p).read()
if '#ifdef __arm__' not in d:
    d=d.replace('#include <smmintrin.h>\n#include <xmmintrin.h>',
                 '#if defined(__i386__) || defined(__x86_64__)\n#include <smmintrin.h>\n#include <xmmintrin.h>\n#endif')
    open(p,'w').write(d)
    print('   patched osconfig.h SSE includes for ARM64')
"
fi
if [ -f "$REAPI/include/cssdk/common/mathlib.h" ]; then
  python3 -c "
p='$REAPI/include/cssdk/common/mathlib.h'
d=open(p).read()
old='inline float M_sqrt(float value) {\n\treturn _mm_cvtss_f32(_mm_sqrt_ss(_mm_load_ss(&value)));\n}\n\ninline double M_sqrt(double value) {\n\tdouble ret;\n\tauto v = _mm_load_sd(&value);\n\t_mm_store_sd(&ret, _mm_sqrt_sd(v, v));\n\treturn ret;\n}'
new='inline float M_sqrt(float value) {\n#if defined(__i386__) || defined(__x86_64__)\n\treturn _mm_cvtss_f32(_mm_sqrt_ss(_mm_load_ss(&value)));\n#else\n\treturn sqrtf(value);\n#endif\n}\n\ninline double M_sqrt(double value) {\n#if defined(__i386__) || defined(__x86_64__)\n\tdouble ret;\n\tauto v = _mm_load_sd(&value);\n\t_mm_store_sd(&ret, _mm_sqrt_sd(v, v));\n\treturn ret;\n#else\n\treturn sqrt(value);\n#endif\n}'
if old in d:
    d=d.replace(old,new)
    open(p,'w').write(d)
    print('   patched mathlib.h M_sqrt for ARM64')
else:
    print('   mathlib.h already patched or target not found')
"
fi

rm -f "$REAPI/version/reapi_version.inc" "$REAPI/version/appversion.h"
bash "$REAPI/version/appversion.sh" "$SRC/reapi" reapi
REAPI_PATCHED="$REAPI/.reapi-abi-patched"
if [ ! -f "$REAPI_PATCHED" ]; then
python3 -c "
import os, sys, re
reapi = sys.argv[1]
p = os.path.join(reapi, 'src', 'hook_callback.h')
if os.path.exists(p):
    d=open(p).read()
    d=re.sub(r'(?<![:\w])min\(', 'std::min<static_cast<size_t>>(', d) if False else d
    d=d.replace('args_count = min(arg_count, MAX_HOOKCHAIN_ARGS)',
                 'args_count = std::min(static_cast<size_t>(arg_count), static_cast<size_t>(MAX_HOOKCHAIN_ARGS))')
    d=d.replace('std::min(arg_count, MAX_HOOKCHAIN_ARGS)',
                 'std::min(static_cast<size_t>(arg_count), static_cast<size_t>(MAX_HOOKCHAIN_ARGS))')
    open(p,'w').write(d)
p = os.path.join(reapi, 'src', 'hook_callback.h')
if os.path.exists(p):
    d=open(p).read()
    old_assert = 'static_assert(sizeof(T) <= sizeof(int), \"invalid hookchain argument size > sizeof(int)\");'
    new_assert = '#if defined(__LP64__) || defined(_WIN64)\\n\\t// On 64-bit, args are stored by address (size_t handle), not value\\n#else\\n\\tstatic_assert(sizeof(T) <= sizeof(int), \"invalid hookchain argument size > sizeof(int)\");\\n#endif'
    d=d.replace(old_assert, new_assert)
    open(p,'w').write(d)
p = os.path.join(reapi, 'src', 'natives', 'natives_helper.h')
if os.path.exists(p):
    d=open(p).read()
    old='operator size_t() const\n\t{\n\t\treturn size_t(m_value);\n\t}'
    new='#if ULONG_MAX != SIZE_MAX\n\toperator size_t() const\n\t{\n\t\treturn size_t(m_value);\n\t}\n#endif'
    d=d.replace(old,new)
    open(p,'w').write(d)
p = os.path.join(reapi, 'src', 'hook_list.cpp')
if os.path.exists(p):
    d=open(p).read()
    d=d.replace(
        'inline size_t getFwdParamType(void(*)(ULONG))                   { return FP_CELL;   }',
        '#if defined(_WIN64)\ninline size_t getFwdParamType(void(*)(ULONG))                   { return FP_CELL;   }\n#endif')
    d=d.replace(
        'inline size_t getFwdParamType(void(*)(float))                   { return FP_FLOAT;  }',
        'template<typename T>\ninline size_t getFwdParamType(void(*)(T))                      { return FP_CELL;   }\ninline size_t getFwdParamType(void(*)(float))                   { return FP_FLOAT;  }')
    open(p,'w').write(d)
import glob
for f in glob.glob(os.path.join(reapi, 'src', 'natives', '*.cpp')):
    d=open(f).read()
    import re as _re
    d2 = _re.sub(r'\(cell\)(get_member_direct<)', r'(cell)(uintptr_t)\1', d)
    if d2 != d:
        open(f,'w').write(d2)
        print(f'   patched {os.path.basename(f)} pointer casts')
p = os.path.join(reapi, 'src', 'hook_list.cpp')
if os.path.exists(p):
    d=open(p).read()
    d = _re.sub(r'\(cell\)(get_member_direct<)', r'(cell)(uintptr_t)\1', d)
    open(p,'w').write(d)
p = os.path.join(reapi, 'common', 'stdc++compat.cpp')
if os.path.exists(p):
    os.remove(p)
    print('   removed stdc++compat.cpp (not needed on Android)')
print('   patched reapi sources for ARM64')
" "$REAPI"
touch "$REAPI_PATCHED"
fi
# Xash3D 64-bit: MAKE_STRING may return a negative string_t offset (string pool
# mmap'd near the game dll, engine strings below it). ReAPI's STRING macro casts
# the offset to unsigned int, turning a small negative offset into a wild
# pointer (crash in KeyValue on the worldspawn mapname). Use signed offsets,
# like ReGameDLL does under XASH_64BIT. Idempotent: runs on every build.
python3 -c "
import os, sys
reapi = sys.argv[1]
p = os.path.join(reapi, 'include', 'cssdk', 'dlls', 'qstring.h')
d = open(p).read()
orig = d
d = d.replace(
    '#define STRING(offset)   ((const char *)(gpGlobals->pStringBase + (unsigned int)(offset)))',
    '#define STRING(offset)   ((const char *)(gpGlobals->pStringBase + (int)(offset)))')
d = d.replace(
    '#define MAKE_STRING(str) ((unsigned int)(str) - (unsigned int)(STRING(0)))',
    '#define MAKE_STRING(str) ((int)((const char *)(str) - STRING(0)))')
d = d.replace('using qstring_t = unsigned int;', 'using qstring_t = int;')
if d == orig and '(int)(offset)' not in d:
    sys.exit('ERROR: qstring.h STRING macro not found in ' + p)
if d != orig:
    open(p, 'w').write(d)
    print('   patched qstring.h STRING/MAKE_STRING for signed Xash64 offsets')
" "$REAPI"
# With PAWN_CELL_SIZE=64, cell/ucell arguments make getApiType() ambiguous
# (long long / unsigned long match int, unsigned and ULONG equally badly).
# Add exact overloads for 64-bit cells only. Idempotent: runs on every build.
python3 -c "
import os, sys
reapi = sys.argv[1]
p = os.path.join(reapi, 'src', 'hook_callback.h')
d = open(p).read()
orig = d
old = 'inline AType getApiType(ULONG)          { return ATYPE_INTEGER; }'
new = old + chr(10) + '#if PAWN_CELL_SIZE == 64' + chr(10) + \
    'inline AType getApiType(cell)           { return ATYPE_INTEGER; }' + chr(10) + \
    'inline AType getApiType(ucell)          { return ATYPE_INTEGER; }' + chr(10) + \
    '#endif'
if old in d and 'getApiType(cell)' not in d:
    d = d.replace(old, new)
if d == orig and 'getApiType(cell)' not in d:
    sys.exit('ERROR: hook_callback.h getApiType(ULONG) overload not found in ' + p)
if d != orig:
    open(p, 'w').write(d)
    print('   patched hook_callback.h getApiType cell/ucell overloads for PAWN_CELL_SIZE=64')
" "$REAPI"
# hook_manager.h declares addHandler returning cell, but hook_manager.cpp
# defines it returning int. Identical types at PAWN_CELL_SIZE=32, a hard
# error at 64. Make the definition match the declaration on both ABIs.
python3 -c "
import os, sys
reapi = sys.argv[1]
p = os.path.join(reapi, 'src', 'hook_manager.cpp')
d = open(p).read()
orig = d
old = 'int CHookManager::addHandler(AMX *amx, int func, const char *funcname, int forward, bool post) const'
new = 'cell CHookManager::addHandler(AMX *amx, int func, const char *funcname, int forward, bool post) const'
if old in d:
    d = d.replace(old, new)
if d == orig and new not in d:
    sys.exit('ERROR: hook_manager.cpp addHandler definition not found in ' + p)
if d != orig:
    open(p, 'w').write(d)
    print('   patched hook_manager.cpp addHandler return type to cell')
" "$REAPI"
# natives_common.cpp: min(cell, MAX_INFO_STRING-int) deduces conflicting
# types at PAWN_CELL_SIZE=64. Pin the template argument to cell.
python3 -c "
import os, sys
reapi = sys.argv[1]
p = os.path.join(reapi, 'src', 'natives', 'natives_common.cpp')
d = open(p).read()
orig = d
old = 'size_t maxlen = (params[arg_maxlen] > 0) ? min(params[arg_maxlen], MAX_INFO_STRING) : MAX_INFO_STRING;'
new = 'size_t maxlen = (params[arg_maxlen] > 0) ? (size_t)min<cell>(params[arg_maxlen], (cell)MAX_INFO_STRING) : (size_t)MAX_INFO_STRING;'
if old in d:
    d = d.replace(old, new)
if d == orig and new not in d:
    sys.exit('ERROR: natives_common.cpp maxlen min() line not found in ' + p)
if d != orig:
    open(p, 'w').write(d)
    print('   patched natives_common.cpp maxlen min<cell> for PAWN_CELL_SIZE=64')
" "$REAPI"
# natives_members.cpp: Pawn arrays are cell arrays. int* aliases of the
# cell* value/dest pointers fail to compile at PAWN_CELL_SIZE=64, and the
# (float*) cast for MEMBER_DOUBLE reads half of a 64-bit REAL (double).
python3 -c "
import os, sys
reapi = sys.argv[1]
p = os.path.join(reapi, 'src', 'natives', 'natives_members.cpp')
d = open(p).read()
orig = d
d = d.replace('int *pSignals = value;', 'cell *pSignals = value;')
d = d.replace('int *pSignals = dest;', 'cell *pSignals = dest;')
d = d.replace('set_member<double>(pdata, member->offset, *(float *)value, element);',
              'set_member<double>(pdata, member->offset, *(REAL *)value, element);')
if d == orig and 'cell *pSignals = value;' not in d:
    sys.exit('ERROR: natives_members.cpp pSignals lines not found in ' + p)
if d != orig:
    open(p, 'w').write(d)
    print('   patched natives_members.cpp pSignals cell* and REAL cast for PAWN_CELL_SIZE=64')
" "$REAPI"
# natives_common.cpp GetSequenceInfo: by-ref Pawn args are cell (flags) and
# REAL (floats; double at 64-bit). Writing through int*/float* aliases only
# touches half of each cell. Use locals, then write back through cell*/REAL*.
python3 -c "
import os, sys
reapi = sys.argv[1]
p = os.path.join(reapi, 'src', 'natives', 'natives_common.cpp')
d = open(p).read()
orig = d
old = '\tint* pflags = reinterpret_cast<int*>(getAmxAddr(amx, params[arg_flags]));\n\tfloat* pframerate = reinterpret_cast<float*>(getAmxAddr(amx, params[arg_framerate]));\n\tfloat* pgroundspeed = reinterpret_cast<float*>(getAmxAddr(amx, params[arg_groundspeed]));'
new = '\tint flags = 0;\n\tfloat framerate = 0.0f;\n\tfloat groundspeed = 0.0f;'
if old in d:
    d = d.replace(old, new)
old2 = 'return (cell)GetSequenceInfo2(pEntity, pflags, pframerate, pgroundspeed);'
new2 = 'bool seqret = GetSequenceInfo2(pEntity, &flags, &framerate, &groundspeed);\n\n\t*reinterpret_cast<cell *>(getAmxAddr(amx, params[arg_flags])) = flags;\n\t*reinterpret_cast<REAL *>(getAmxAddr(amx, params[arg_framerate])) = framerate;\n\t*reinterpret_cast<REAL *>(getAmxAddr(amx, params[arg_groundspeed])) = groundspeed;\n\n\treturn (cell)seqret;'
if old2 in d:
    d = d.replace(old2, new2)
if d == orig and 'bool seqret = GetSequenceInfo2' not in d:
    sys.exit('ERROR: natives_common.cpp GetSequenceInfo block not found in ' + p)
if d != orig:
    open(p, 'w').write(d)
    print('   patched natives_common.cpp GetSequenceInfo by-ref writes for PAWN_CELL_SIZE=64')
" "$REAPI"
# natives_misc.cpp: clamp(cell, int, int) deduces conflicting types at
# PAWN_CELL_SIZE=64, and InitializePlayerCounts takes int& while the Pawn
# by-ref args are cell&. Pin clamp to cell; round-trip the counts through
# int locals (write-back preserves any in-place modification).
python3 -c "
import os, sys
reapi = sys.argv[1]
p = os.path.join(reapi, 'src', 'natives', 'natives_misc.cpp')
d = open(p).read()
orig = d
old1 = 'startIndex = clamp(startIndex, AMX_NULLENT, gpGlobals->maxEntities - 1);'
new1 = 'startIndex = clamp<cell>(startIndex, (cell)AMX_NULLENT, (cell)(gpGlobals->maxEntities - 1));'
if old1 in d:
    d = d.replace(old1, new1)
old2 = 'CSGameRules()->InitializePlayerCounts(numAliveTerrorist, numAliveCT, numDeadTerrorist, numDeadCT);'
new2 = 'int numAliveTerroristI = (int)numAliveTerrorist;' + chr(10) + \\
    '\tint numAliveCTI = (int)numAliveCT;' + chr(10) + \\
    '\tint numDeadTerroristI = (int)numDeadTerrorist;' + chr(10) + \\
    '\tint numDeadCTI = (int)numDeadCT;' + chr(10) + chr(10) + \\
    '\tCSGameRules()->InitializePlayerCounts(numAliveTerroristI, numAliveCTI, numDeadTerroristI, numDeadCTI);' + chr(10) + chr(10) + \\
    '\tnumAliveTerrorist = numAliveTerroristI;' + chr(10) + \\
    '\tnumAliveCT = numAliveCTI;' + chr(10) + \\
    '\tnumDeadTerrorist = numDeadTerroristI;' + chr(10) + \\
    '\tnumDeadCT = numDeadCTI;'
if old2 in d:
    d = d.replace(old2, new2)
if d == orig and 'clamp<cell>' not in d:
    sys.exit('ERROR: natives_misc.cpp clamp/InitializePlayerCounts lines not found in ' + p)
if d != orig:
    open(p, 'w').write(d)
    print('   patched natives_misc.cpp clamp<cell> and InitializePlayerCounts int round-trip for PAWN_CELL_SIZE=64')
" "$REAPI"
# mod_regamedll_api.cpp: RegamedllApi_Init dlopens GINFO_DLL_FULLPATH. On
# Android the running gamedll was loaded by metadroid from the client app
# native dir while the reported path points into the game dir (whose copy
# cannot be dlopen-ed), so init silently fails and every ReGameDLL native
# and hook reports unavailable. Fall back to the already-loaded module
# found by basename via dl_iterate_phdr, reopened by its real path.
python3 -c "
import os, sys
reapi = sys.argv[1]
p = os.path.join(reapi, 'src', 'mods', 'mod_regamedll_api.cpp')
d = open(p).read()
orig = d
old_head = 'bool RegamedllApi_Init()\n{\n'
new_head = '#include <link.h>\n\nstruct FindLoadedModuleCtx\n{\n\tconst char *basename;\n\tconst char *found;\n};\n\nstatic int FindLoadedModuleCallback(struct dl_phdr_info *info, size_t, void *data)\n{\n\tauto *ctx = static_cast<FindLoadedModuleCtx *>(data);\n\tconst char *name = info->dlpi_name;\n\tif (!name || !*name)\n\t\treturn 0;\n\n\tconst char *base = strrchr(name, \'/\');\n\tbase = base ? base + 1 : name;\n\n\tif (!strcmp(base, ctx->basename))\n\t{\n\t\tctx->found = name;\n\t\treturn 1;\n\t}\n\n\treturn 0;\n}\n\nbool RegamedllApi_Init()\n{\n'
if old_head in d and 'FindLoadedModuleCtx' not in d:
    d = d.replace(old_head, new_head)
old_block = '\tCSysModule *gameModule = Sys_GetModuleHandle(szGameDLLModule);\n\tif (!gameModule)\n\t\treturn false;\n'
new_block = '\tCSysModule *gameModule = Sys_GetModuleHandle(szGameDLLModule);\n\tif (!gameModule)\n\t{\n\t\tconst char *bname = strrchr(szGameDLLModule, \'/\');\n\t\tbname = bname ? bname + 1 : szGameDLLModule;\n\n\t\tFindLoadedModuleCtx ctx = { bname, nullptr };\n\t\tdl_iterate_phdr(FindLoadedModuleCallback, &ctx);\n\n\t\tif (ctx.found)\n\t\t\tgameModule = Sys_GetModuleHandle(const_cast<char *>(ctx.found));\n\t}\n\n\tif (!gameModule)\n\t\treturn false;\n'
if old_block in d:
    d = d.replace(old_block, new_block)
if d == orig and 'FindLoadedModuleCtx' not in d:
    sys.exit('ERROR: mod_regamedll_api.cpp RegamedllApi_Init not found in ' + p)
if d != orig:
    open(p, 'w').write(d)
    print('   patched mod_regamedll_api.cpp loaded-module fallback for Android gamedll path')
" "$REAPI"
# Cross-DSO dynamic_cast never matches here: ReAPI and libcs each carry
# their own typeinfo copies (RTLD_LOCAL), so every RTTI class check fails
# (get_member/set_member report "has no refs to the base class",
# CHECK_INSTANCE_OF rejects every entity). Downgrade the checks to null
# checks: member offsets are still applied exactly as upstream.
python3 -c "
import os, sys
reapi = sys.argv[1]
jobs = [
    (os.path.join(reapi, 'src', 'member_list.cpp'),
     'return dynamic_cast<cx *>((cx::BaseClass *)pEntity) != nullptr;',
     'return pEntity != nullptr;'),
    (os.path.join(reapi, 'src', 'natives', 'natives_helper.h'),
     'dynamic_cast<x *>((x::BaseClass *)y) == nullptr',
     'y == nullptr'),
    (os.path.join(reapi, 'src', 'entity_callback_dispatcher.cpp'),
     'CBaseToggle *pEntityToggle = dynamic_cast<CBaseToggle *>(pEntity);',
     'CBaseToggle *pEntityToggle = static_cast<CBaseToggle *>(pEntity);'),
]
for p, old, new in jobs:
    d = open(p).read()
    orig = d
    if old in d:
        d = d.replace(old, new)
    if d == orig and new not in d:
        sys.exit('ERROR: dynamic_cast site not found in ' + p)
    if d != orig:
        open(p, 'w').write(d)
        print('   patched %s dynamic_cast check for cross-DSO RTTI' % os.path.basename(p))
" "$REAPI"
# PAWN_CELL_SIZE must match the ABI cell size: ReAPI's bundled
# amxxmodule.h defaults to 32-bit cells, which misreads every native's
# params on the 64-bit runtime (RegisterHookChain always saw func id 0).
REAPI_BASEFLAGS="-std=c++14 -O2 -fPIC -fpermissive -w \
  -DPAWN_CELL_SIZE=$CELL \
  -D_LINUX -DLINUX -DNDEBUG -D_GLIBCXX_USE_CXX11_ABI=0 \
  -DHAVE_STRONG_TYPEDEF -D_stricmp=strcasecmp -D_strnicmp=strncasecmp \
  -D_vsnprintf=vsnprintf -D_snprintf=snprintf \
  -include algorithm -include cstdint -include cstddef \
  -Dmin=std::min -Dmax=std::max \
  -I$REAPI/include -I$REAPI/include/cssdk/common -I$REAPI/include/cssdk/dlls \
  -I$REAPI/include/cssdk/engine -I$REAPI/include/cssdk/game_shared \
  -I$REAPI/include/cssdk/pm_shared -I$REAPI/include/cssdk/public \
  -I$REAPI/include/metamod -I$REAPI/src -I$REAPI/src/mods -I$REAPI/src/natives \
  -I$REAPI/version -I$REAPI/common"
REAPI_SRCS=""
for f in "$REAPI"/src/*.cpp "$REAPI"/src/natives/*.cpp "$REAPI"/src/mods/*.cpp \
         "$REAPI"/common/*.cpp \
         "$REAPI"/include/cssdk/public/interface.cpp; do
  [ -e "$f" ] || continue
  bn=$(basename "$f" .cpp)
  "$CXX" $REAPI_BASEFLAGS -c "$f" -o "$TMP/mod-reapi/$bn.o"
  REAPI_SRCS="$REAPI_SRCS $TMP/mod-reapi/$bn.o"
done
"$CXX" -shared -o "$OUT/lib/$ABI/libreapi_amxx_$MOD_SUFFIX.so" $REAPI_SRCS \
  -static-libstdc++ -static-libgcc \
  -Wl,--whole-archive "$SYSROOT_LIB/libc++_static.a" -Wl,--no-whole-archive \
  "$SYSROOT_LIB/libc++abi.a" -ldl -lm
echo "   reapi -> $(ls -l "$OUT/lib/$ABI/libreapi_amxx_$MOD_SUFFIX.so" | awk '{print $5}') bytes"
fi

if want yapb; then
echo "== building yapb =="
YAPBBUILD="$TMP/yapb-build"
cmake -S "$YAPB" -B "$YAPBBUILD" \
  -GNinja \
  -DCMAKE_C_COMPILER_LAUNCHER="${CCACHE:-}" \
  -DCMAKE_CXX_COMPILER_LAUNCHER="${CCACHE:-}" \
  -DCMAKE_TOOLCHAIN_FILE="$NDK/build/cmake/android.toolchain.cmake" \
  -DANDROID_ABI=$ABI \
  -DANDROID_PLATFORM=android-24 \
  -DANDROID_STL=c++_static \
  -DCMAKE_BUILD_TYPE=Release
cmake --build "$YAPBBUILD" -j"$(nproc)"
YAPB_SO=$(find "$YAPBBUILD" -name "libyapb*.so" -o -name "yapb*.so" | head -1)
if [ -n "$YAPB_SO" ]; then
  cp "$YAPB_SO" "$OUT/lib/$ABI/libyapb.so"
  echo "   yapb -> $(ls -l "$OUT/lib/$ABI/libyapb.so" | awk '{print $5}') bytes"
else
  echo "WARN: yapb lib not found, skipping"
fi
fi

if want client || want menu; then
echo "== building client (cs16-client, crash handler) =="
CLIENT_SRC="$REPO_ROOT/cs16-client"
CLIENT_BUILD="$TMP/client-build"
if [ -f "$CLIENT_SRC/.gitmodules" ]; then
  if [ -d "$CLIENT_SRC/.git" ]; then
    git -C "$CLIENT_SRC" submodule update --init --recursive 2>&1 | head -20 || true
  else
    echo "   cs16-client .git missing, fetching submodules manually"
    for mod in "3rdparty/mainui_cpp|https://github.com/Velaron/mainui_cpp|4922113b7477d9073e9f483f46b0e10b3be888b7" "3rdparty/miniutl|https://github.com/FWGS/MiniUTL|048a416f4c54c501dfd728fd792bfdc9f2883f51"; do
      IFS='|' read -r path url rev <<< "$mod"
      if [ ! -f "$CLIENT_SRC/$path/CMakeLists.txt" ] && [ ! -f "$CLIENT_SRC/$path/README.md" ]; then
        rm -rf "$CLIENT_SRC/$path"
        git clone --depth 1 "$url" "$CLIENT_SRC/$path" 2>&1 | tail -2 || true
        if [ -n "$rev" ]; then
          git -C "$CLIENT_SRC/$path" fetch --depth 1 origin "$rev" 2>&1 | tail -1 || true
          git -C "$CLIENT_SRC/$path" checkout "$rev" 2>&1 | tail -1 || true
        fi
        if [ -f "$CLIENT_SRC/$path/.gitmodules" ]; then
          git -C "$CLIENT_SRC/$path" submodule update --init --recursive --depth 1 2>&1 | tail -2 || true
        fi
      fi
    done
  fi
fi
if [ -d "$CLIENT_SRC/3rdparty/miniutl" ] && [ -d "$CLIENT_SRC/3rdparty/mainui_cpp/miniutl" ]; then
  echo "   mainui: replacing miniutl submodule with client-compatible pin (048a416f)"
  rm -rf "$CLIENT_SRC/3rdparty/mainui_cpp/miniutl"
  cp -a "$CLIENT_SRC/3rdparty/miniutl/." "$CLIENT_SRC/3rdparty/mainui_cpp/miniutl/"
fi
cmake -S "$CLIENT_SRC" -B "$CLIENT_BUILD" \
  -GNinja \
  -DCMAKE_C_COMPILER_LAUNCHER="${CCACHE:-}" \
  -DCMAKE_CXX_COMPILER_LAUNCHER="${CCACHE:-}" \
  -DCMAKE_TOOLCHAIN_FILE="$NDK/build/cmake/android.toolchain.cmake" \
  -DANDROID_ABI=$ABI \
  -DANDROID_PLATFORM=android-24 \
  -DANDROID_STL=c++_static \
  -DCMAKE_BUILD_TYPE=Release \
  -DCMAKE_C_FLAGS_RELEASE="-O2 -g" \
  -DCMAKE_CXX_FLAGS_RELEASE="-O2 -g" \
  -DCMAKE_POLICY_VERSION_MINIMUM=3.5 \
  -DCS16_PATCHER_VERSION="${RELEASE_VERSION:-dev}" \
  -DBUILD_CLIENT=ON -DBUILD_SERVER=OFF -DBUILD_MAINUI=ON -DMAINUI_NAME=menu -DMAINUI_USE_STB=ON -DMAINUI_RENDER_PICBUTTON_TEXT=ON
if want client; then
cmake --build "$CLIENT_BUILD" --target client -j"$(nproc)"
CLIENT_SO=""
if [ -d "$CLIENT_BUILD" ]; then
  CLIENT_SO=$(find "$CLIENT_BUILD" -name "libclient_android_*.so" -o -name "client_android_*.so" | head -1)
fi
if [ -n "$CLIENT_SO" ]; then
  cp "$CLIENT_SO" "$OUT/lib/$ABI/libclient_android_$RUNTIME_SUFFIX.so"
  echo "   client -> $(ls -l "$OUT/lib/$ABI/libclient_android_$RUNTIME_SUFFIX.so" | awk '{print $5}') bytes"
else
  echo "WARN: client lib not found, skipping"
fi
fi
if want menu; then
cmake --build "$CLIENT_BUILD" --target menu -j"$(nproc)"
MENU_SO=""
if [ -d "$CLIENT_BUILD" ]; then
  MENU_SO=$(find "$CLIENT_BUILD" -name "libmenu*.so" | head -1)
fi
if [ -n "$MENU_SO" ]; then
  cp "$MENU_SO" "$OUT/lib/$ABI/libmenu_android_$RUNTIME_SUFFIX.so"
  echo "   menu -> $(ls -l "$OUT/lib/$ABI/libmenu_android_$RUNTIME_SUFFIX.so" | awk '{print $5}') bytes"
else
  echo "WARN: menu lib not found, skipping"
fi
fi
fi

if want plugins; then
echo "== building host pawncc (64-bit cells) =="
LIBPC="$AMXX/compiler/libpc300"
PC_BUILD="$TMP/libpc300"
mkdir -p "$PC_BUILD/obj"
PC_COMMON="-std=gnu17 -O0 -fPIC -DPAWN_CELL_SIZE=64 -DHAVE_I64 -DLINUX \
  -DHAVE_UNISTD_H -DHAVE_INTTYPES_H -DHAVE_STDINT_H -DHAVE_ALLOCA_H -I$LIBPC"
for s in sc1 sc2 sc3 sc4 sc5 sc6 sc7 scvars scmemfil scstate sclist sci18n \
         pawncc libpawnc prefix memfile sp_symhash; do
  f="$LIBPC/$s.c"
  [ -e "$f" ] || continue
  "$HOSTCC" $PC_COMMON -DNO_MAIN -DPAWNC_DLL -D_GNU_SOURCE \
    -c "$f" -o "$PC_BUILD/obj/$s.o"
done
"$HOSTCC" -shared -o "$PC_BUILD/amxxpc32.so" "$PC_BUILD"/obj/*.o -lm -lpthread
cp "$PC_BUILD/amxxpc32.so" "$PC_BUILD/amxxpc.so"

Z_DIR="$AMXX/third_party/zlib"
for f in "$Z_DIR"/*.c; do
  [ -e "$f" ] || continue
  "$HOSTCC" -O2 -fPIC -D_GNU_SOURCE -c "$f" -o "$PC_BUILD/obj/zlib-$(basename "${f%.c}").o"
done

PAWNCC=""
if command -v "$HOSTCXX" >/dev/null 2>&1 || [ -x "$HOSTCXX" ]; then
  "$HOSTCXX" -O2 -std=c++14 -DPAWN_CELL_SIZE=64 -DHAVE_I64 -DHAVE_STDINT_H \
    -DLINUX -DAMX_ANSIONLY \
    -I"$LIBPC" -I"$AMXX/public" -I"$AMXX/compiler/amxxpc" -I"$AMXX/third_party" \
    -o "$PC_BUILD/amxxpc" "$AMXX/compiler/amxxpc"/amxxpc.cpp \
    "$AMXX/compiler/amxxpc"/Binary.cpp "$AMXX/compiler/amxxpc"/amx.cpp \
    "$PC_BUILD"/obj/zlib-*.o
  PAWNCC="$PC_BUILD/amxxpc"
else
  echo "   host $HOSTCXX not found, skipping plugin compilation"
fi

if [[ -n "$PAWNCC" && -n "$PLUGINS_SRC" && -d "$PLUGINS_SRC" ]]; then
  echo "== compiling plugins (64-bit cells) =="
  mkdir -p "$LOGS_DIR"
  extra_inc=(-i"$AMXX/plugins/include")
  [ -d "$PLUGINS_SRC/include" ] && extra_inc+=(-i"$PLUGINS_SRC/include")
  for f in "$PLUGINS_SRC"/*.sma; do
    [ -e "$f" ] || continue
    local_out="$OUT/plugins/$(basename "${f%.sma}.amxx")"
    set +e
    out=$( ( cd "$PC_BUILD" && LC_ALL=C.UTF-8 LANG=C.UTF-8 stdbuf -oL -eL \
             "$PAWNCC" "${extra_inc[@]}" -o"$local_out" "$f" ) 2>&1 )
    rc=$?
    set -e
    if [ $rc -ne 0 ]; then
      echo "   FAILED: $f (rc=$rc)" >&2
      printf '%s\n' "$out" >&2
      {
        printf '\n===== %s rc=%d : %s =====\n' "$(date -Is)" "$rc" "$f"
        printf '%s\n' "$out"
      } >> "$ERROR_LOG"
      if command -v python3 >/dev/null 2>&1; then
        LC_ALL=C.UTF-8 python3 - "$f" "$local_out" "$AMXX/plugins/include" "$PC_BUILD" <<'PY' >&2 || true
import ctypes, os, sys
sma, outfile, inc, build = sys.argv[1:5]
os.chdir(build)
lib = ctypes.CDLL("./amxxpc32.so")
f = lib.Compile64
f.restype = ctypes.c_int
f.argtypes = [ctypes.c_int, ctypes.POINTER(ctypes.c_char_p)]
args = ["amxxpc", "-i" + inc, "-o" + outfile, sma]
argv = (ctypes.c_char_p * len(args))(*(a.encode() for a in args))
rc = f(len(args), argv)
print(f"[lib-only] Compile64 rc={rc} file_exists={os.path.exists(outfile)}", file=sys.stderr)
PY
      fi
      exit 1
    fi
    echo "   $(basename "$f") OK"
    { printf '%s\n' "$out"; } >> "$COMPILER_LOG"
  done
fi
fi

if want compiler; then
echo "== building amxxpc for $ABI (embedded, cell $CELL) =="
PC_DEV="$TMP/amxxpc-$ABI"
rm -rf "$PC_DEV"
mkdir -p "$PC_DEV"
PC_DEV_COMMON="-std=gnu17 -O2 -fPIC -DPAWN_CELL_SIZE=$CELL -DHAVE_I64 -DLINUX \
  -DHAVE_UNISTD_H -DHAVE_INTTYPES_H -DHAVE_STDINT_H -DHAVE_ALLOCA_H \
  -D__BYTE_ORDER=__LITTLE_ENDIAN -D__LITTLE_ENDIAN -I$LIBPC"
for s in sc1 sc2 sc3 sc4 sc5 sc6 sc7 scvars scmemfil scstate sclist sci18n \
         pawncc libpawnc prefix memfile sp_symhash; do
  f="$LIBPC/$s.c"
  [ -e "$f" ] || continue
  "$CC" $PC_DEV_COMMON -DNO_MAIN -DPAWNC_DLL -D_GNU_SOURCE -c "$f" -o "$PC_DEV/$s.o"
done
"$CXX" -shared -static-libstdc++ -o "$PC_DEV/amxxpc32.so" "$PC_DEV"/*.o -lm -ldl \
  -Wl,--whole-archive "$SYSROOT_LIB/libc++_static.a" -Wl,--no-whole-archive "$SYSROOT_LIB/libc++abi.a"
mkdir -p "$PC_DEV/zobj"
for f in "$AMXX/third_party/zlib"/*.c; do
  [ -e "$f" ] || continue
  "$CC" -O2 -fPIC -c "$f" -o "$PC_DEV/zobj/$(basename "${f%.c}").o"
done
"$CXX" -O2 -std=c++14 -DPAWN_CELL_SIZE=$CELL -DHAVE_I64 -DHAVE_STDINT_H \
  -DLINUX -DAMX_ANSIONLY -D__BYTE_ORDER=__LITTLE_ENDIAN -D__LITTLE_ENDIAN \
  -I"$LIBPC" -I"$AMXX/public" -I"$AMXX/compiler/amxxpc" -I"$AMXX/third_party" \
  -o "$PC_DEV/amxxpc" "$AMXX/compiler/amxxpc"/amxxpc.cpp \
  "$AMXX/compiler/amxxpc"/Binary.cpp "$AMXX/compiler/amxxpc"/amx.cpp \
  "$PC_DEV"/zobj/*.o \
  -static-libstdc++ -static-libgcc \
  -Wl,--whole-archive "$SYSROOT_LIB/libc++_static.a" -Wl,--no-whole-archive \
  "$SYSROOT_LIB/libc++abi.a" -ldl -lm -pthread
mkdir -p "$OUT/compiler/$ABI"
cp "$PC_DEV/amxxpc" "$PC_DEV/amxxpc32.so" "$OUT/compiler/$ABI/"
echo "   amxxpc -> $(ls -l "$OUT/compiler/$ABI/amxxpc" | awk '{print $5}') bytes"
fi

echo "ALL_BUILT"
ls -l "$OUT/lib/$ABI/" "$OUT/plugins" "$OUT/compiler/$ABI" || true
