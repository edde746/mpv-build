#!/usr/bin/env bash
# Compile the production AudioTrack clock, write, and reset paths and drive
# them with deterministic JNI delays: passthrough and PCM clocks, startup,
# E-AC3 counter wrap, partial writes across stop/reset/recreation, DTS-HD
# unwrapping, a stalled raw TrueHD track demoting to decode, the 3 s recreate
# retry, audio-stream-silence feeding and stand-down, a playing track whose
# core has no audio waiting (backing off to 50 ms) instead of writing nothing,
# pause/resume without a flush, with a passthrough resume held until the
# playhead moves and the core's clock (buffer.c) restarted once it returns,
# the audio priority the thread that opens a passthrough track runs at, the
# encoding of a PCM track by its channels, a PCM timestamp carried on past the
# frames written, and what each write error costs.
# Pass an already-patched mpv tree for offline use; otherwise fetch and patch
# the pinned source in a temporary directory. No Android device is needed.
set -euo pipefail

root="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)"
source_dir="${1:-}"
workdir="$(mktemp -d)"
trap 'rm -rf "$workdir"' EXIT

if [[ -z "$source_dir" ]]; then
    source_dir="$workdir/source"
    # The pin contract lives in scripts/patches.py: it resolves the
    # override-aware pin, clones the ref, proves HEAD is the pinned commit
    # and applies the resolved mpv/android series.
    (cd "$root" && python3 scripts/patches.py fetch-pinned mpv android "$source_dir")
fi

src="$source_dir/audio/out/ao_audiotrack.c"
E="$root/scripts/extract.py"

# The clock: the raw-sync enum, the private state, and the four functions that
# read it. Exercise the deadline actually handed to ao_read_data, not a test-side
# reimplementation of that arithmetic; the write/watchdog loop stays on Android.
python3 "$E" type "$src" "$workdir/audiotrack_clock.inc" --name priv
python3 "$E" define "$src" "$workdir/audiotrack_clock.inc" --append \
    --name PLAYHEAD_STEP_MS --name PLAYHEAD_STEP_MIN_NS --name PLAYHEAD_STEP_MAX_LINES \
    --name KA_HEAD_STILL_NS --name KA_QUEUE_NS --name HEAD_SAMPLE_NS
python3 "$E" symbol "$src" "$workdir/audiotrack_clock.inc" --append \
    --fn AudioTrack_resetPlayheadSmoothing --fn AudioTrack_smoothPlayhead \
    --fn head_rate --fn head_jump_is_wrap --fn AudioTrack_requalifyTimestamp --fn AudioTrack_distrustTimestamp \
    --fn AudioTrack_getPlaybackHeadPosition --fn AudioTrack_observePlayheadStep \
    --fn AudioTrack_getLatency --fn write_pending
python3 "$E" range "$src" "$workdir/audiotrack_read.inc" \
    --first "            int read_samples =" --last "ao_read_data(" --last-inclusive
printf '(void)samples;\n' >> "$workdir/audiotrack_read.inc"

# The encoding init opens a PCM track with.
python3 "$E" range "$src" "$workdir/audiotrack_pcm_format.inc" \
    --first "    } else if (ao->format == AF_FORMAT_U8) {" --last "    // ad_spdif already picked"

# The write path: the IEC61937 carriers, the stall constants, then every
# production function it drives.
python3 "$E" type "$src" "$workdir/audiotrack_write.inc" --member RAW_SYNC_PA
python3 "$E" type "$src" "$workdir/audiotrack_write.inc" --append --name priv
python3 "$E" define "$src" "$workdir/audiotrack_write.inc" --append \
    --name IEC61937_AC3 --name IEC61937_DTS1 --name IEC61937_DTS2 \
    --name IEC61937_DTS3 --name IEC61937_DTSHD --name IEC61937_EAC3 \
    --name IEC61937_TRUEHD --name MAT_FRAME_SIZE --name MAT_BURST_SIZE \
    --name MAT_START_LEN --name MAT_MIDDLE_POS --name MAT_MIDDLE_LEN --name MAT_END_POS \
    --name THD_UNITS_PER_S --name THD_MAX_UNIT --name THD_GROUP_UNITS \
    --name DTSHD_BURST_HEADER \
    --name STALL_TIMEOUT_NS --name STALL_RECOVERED_NS --name STALL_MAX_RECREATES --name STALL_POLL_NS \
    --name RECREATE_GRACE_NS --name RECREATE_RETRY_NS \
    --name RESUME_HEAD_WAIT_NS --name RESUME_HEAD_POLL_NS \
    --name THREAD_PRIORITY_AUDIO --name ERROR_NATIVE_DEAD_OBJECT \
    --name PLAYHEAD_STEP_MS --name PLAYHEAD_STEP_MIN_NS --name PLAYHEAD_STEP_MAX_LINES \
    --name KA_AHEAD_NS --name KA_HEAD_STILL_NS --name KA_POLL_NS --name KA_STALL_LOG_NS \
    --name KA_IDLE_NS --name KA_QUEUE_NS --name KA_LIMIT_NS --name HEAD_SAMPLE_NS
# The silent frames and the IEC preamble the stream-silence path writes.
python3 "$E" region "$src" "$workdir/audiotrack_write.inc" --append --start stream-silence-data
python3 "$E" symbol "$src" "$workdir/audiotrack_write.inc" --append \
    --fn AudioTrack_resetPlayheadSmoothing --fn AudioTrack_thdReset --fn AudioTrack_resetClock \
    --fn AudioTrack_Recreate --fn AudioTrack_smoothPlayhead \
    --fn head_rate --fn head_jump_is_wrap --fn AudioTrack_requalifyTimestamp --fn AudioTrack_distrustTimestamp \
    --fn AudioTrack_getPlaybackHeadPosition --fn AudioTrack_observePlayheadStep \
    --fn AudioTrack_getLatency \
    --fn thd_raw_failed --fn AudioTrack_thdDemote --fn AudioTrack_thdLoseSync \
    --fn AudioTrack_thdPut --fn AudioTrack_thdStreamWord --fn AudioTrack_thdMatWord \
    --fn AudioTrack_thdGroup --fn AudioTrack_thdTake \
    --fn AudioTrack_unwrapIEC61937 --fn dtshd_core_rate \
    --fn iec_burst_bytes --fn ka_default_burst --fn AudioTrack_initKeepAlive \
    --fn AudioTrack_trackBurst --fn AudioTrack_noteLayout \
    --fn AudioTrack_keepAliveAudio --fn AudioTrack_keepAliveStop --fn AudioTrack_keepAlivePad --fn AudioTrack_waitForAudio \
    --fn AudioTrack_writeSilence --fn AudioTrack_keepAlive \
    --fn AudioTrack_adoptDtsHdRate --fn write_pending --fn AudioTrack_write \
    --fn write_found_track_dead --fn AudioTrack_beginRecovery --fn AudioTrack_recreateOrFail \
    --fn AudioTrack_deferredPlay --fn AudioTrack_kaStep --fn ao_thread --fn monitor_thread --fn stop --fn start \
    --fn AudioTrack_readHead --fn AudioTrack_awaitResumedHead --fn set_pause \
    --fn AudioTrack_raisePriority --fn AudioTrack_restorePriority

# The core's side of a resume: buffer.c's ao_set_paused, whose clock restarts
# once the driver's set_pause has returned, and the read that may come before.
python3 "$E" range "$source_dir/audio/out/buffer.c" "$workdir/buffer_pause.inc" \
    --first "static int ao_read_data_locked(struct ao *ao, void **data, int samples," \
    --last "// Read the given amount of samples in the user-provided data buffer."
python3 "$E" range "$source_dir/audio/out/buffer.c" "$workdir/buffer_pause.inc" --append \
    --first "void ao_set_paused(struct ao *ao, bool paused)" \
    --last "// Whether audio is playing."

# An out-of-range double-to-integer conversion is undefined: arm64 saturates
# it, x86-64 happens to wrap it. The sanitizer fails it on every host.
cc -O2 -std=c11 -Wall -Wextra -Werror -I"$workdir" \
    -fsanitize=float-cast-overflow -fno-sanitize-recover=float-cast-overflow \
    -o "$workdir/test" "$root/scripts/test_audiotrack_timing.c" -lm
"$workdir/test"

cc -O2 -std=c11 -Wall -Wextra -Werror -pthread -I"$workdir" \
    -o "$workdir/test_write" "$root/scripts/test_audiotrack_write.c" -lm
"$workdir/test_write"

cc -O2 -std=c11 -Wall -Wextra -Werror -pthread -I"$workdir" \
    -o "$workdir/test_resume" "$root/scripts/test_buffer_resume_clock.c"
"$workdir/test_resume"
