"""Encode two 30-second silent streams for the real device MP3 decoder."""

import ctypes as c
import ctypes.util
from pathlib import Path


def silence(kbps):
    lib = c.CDLL(ctypes.util.find_library("mp3lame") or "libmp3lame.so.0")
    lib.lame_init.restype = c.c_void_p
    handle = c.c_void_p(lib.lame_init())
    if not handle:
        raise MemoryError("lame_init")
    try:
        for name, value in (
            ("num_channels", 2),
            ("in_samplerate", 44100),
            ("out_samplerate", 44100),
            ("brate", kbps),
            ("bWriteVbrTag", 0),
        ):
            if getattr(lib, f"lame_set_{name}")(handle, value) < 0:
                raise ValueError(name)
        if lib.lame_init_params(handle) < 0:
            raise ValueError("lame_init_params")
        pcm = (c.c_short * (44100 * 2))()
        frame = (c.c_ubyte * 65536)()
        stream = bytearray()
        for _ in range(30):
            count = lib.lame_encode_buffer_interleaved(handle, pcm, 44100, frame, len(frame))
            if count < 0:
                raise ValueError(count)
            stream.extend(frame[:count])
        count = lib.lame_encode_flush(handle, frame, len(frame))
        if count < 0:
            raise ValueError(count)
        stream.extend(frame[:count])
        return stream
    finally:
        lib.lame_close(handle)


if __name__ == "__main__":
    output = Path(__file__).resolve().parents[2] / "app/build/network-fixture"
    output.mkdir(parents=True, exist_ok=True)
    for rate in [128, 320]:
        (output / f"{rate}.mp3").write_bytes(silence(rate))
