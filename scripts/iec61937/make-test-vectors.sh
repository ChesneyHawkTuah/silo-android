#!/usr/bin/env bash
# Regenerates the IEC 61937 packer test vectors in
# android-shared/src/androidUnitTest/resources/iec61937/.
#
# Each <name>.spdif is what FFmpeg's IEC 61937 muxer makes of <name>'s stream:
#   ffmpeg -i <input> -c:a copy -f spdif <name>.spdif
# The packers must reproduce it byte for byte. The inputs are short sine tones
# encoded by FFmpeg itself, so no third-party media is involved.
#
# Usage: FFMPEG=/path/to/ffmpeg scripts/iec61937/make-test-vectors.sh
# Use an FFmpeg built from trunk at or after the commit named in the packers'
# file headers; older releases frame TrueHD timing discontinuities differently.
set -euo pipefail

ffmpeg="${FFMPEG:-ffmpeg}"
here="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
out="$(cd "${here}/../.." && pwd)/android-shared/src/androidUnitTest/resources/iec61937"
work="$(mktemp -d)"
trap 'rm -rf "${work}"' EXIT
cd "${work}"

q=(-hide_banner -loglevel error -y)
surround="pan=5.1|c0=c0|c1=c0|c2=c0|c3=c0|c4=c0|c5=c0"
tone() { echo "sine=frequency=440:sample_rate=$1:duration=$2"; }

# TrueHD: 48, 96 and 44.1 kHz, and a 48 kHz stream with 64 access units cut
# out and its input timing shifted, for the MAT padding paths at a timing
# discontinuity.
"${ffmpeg}" "${q[@]}" -f lavfi -i "$(tone 48000 0.25)" -af "${surround}" -c:a truehd -strict -2 truehd_48k.thd
"${ffmpeg}" "${q[@]}" -f lavfi -i "$(tone 96000 0.15)" -ac 2 -c:a truehd -strict -2 truehd_96k.thd
"${ffmpeg}" "${q[@]}" -f lavfi -i "$(tone 44100 0.15)" -ac 2 -c:a truehd -strict -2 truehd_44k1.thd
python3 -I "${here}/truehd_edit.py" truehd_48k.thd truehd_48k_cut.thd "0-128,192-256:+200,256-:+100"
for name in truehd_48k truehd_96k truehd_44k1 truehd_48k_cut; do
  "${ffmpeg}" "${q[@]}" -i "${name}.thd" -c:a copy -f spdif "${name}.spdif"
done

mkdir -p "${out}"
for file in ./*.thd ./*.dts ./*.spdif; do
  [ -e "${file}" ] || continue
  gzip -9 -n -c "${file}" > "${out}/$(basename "${file}").gz"
done
echo "Wrote $(ls "${out}" | wc -l) files to ${out}"
