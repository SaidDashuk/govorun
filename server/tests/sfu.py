"""Publish a single E2EE microphone track to synthetic participants, using only in-memory grants."""
import asyncio
import json
import logging
import os
import struct
import sys
from livekit import rtc

logging.disable(logging.CRITICAL)


async def main(grants):
    rooms = [rtc.Room() for _ in grants]
    received = [asyncio.Event() for _ in grants[1:]]
    listeners = []
    samples = set()
    failures = []
    source = rtc.AudioSource(48000, 1)

    async def read(track, signal):
        stream = rtc.AudioStream(track)
        try:
            async for item in stream:
                samples.add(signal)
                if max(item.frame.data, default=0) > 50:
                    signal.set()
                    return
        except Exception as exc:
            failures.append(type(exc).__name__)
        finally:
            await stream.aclose()

    def register(room, signal):
        @room.on("track_subscribed")
        def track_added(track, publication, participant):
            if track.kind == rtc.TrackKind.KIND_AUDIO:
                listeners.append(asyncio.create_task(read(track, signal)))

    async def join(room, grant):
        await room.connect(grant["url"], grant["token"], options=rtc.RoomOptions(
            encryption=rtc.E2EEOptions(), connect_timeout=15))

    try:
        for client, signal in zip(rooms[1:], received):
            register(client, signal)
        for i in range(0,len(rooms),5):
            await asyncio.gather(*(join(room, grant) for room, grant in zip(rooms[i:i+5], grants[i:i+5])))
        publisher = rooms[0].local_participant
        key = os.urandom(32)
        for room in rooms:
            room.e2ee_manager.key_provider.set_key(publisher.identity, key, 0)
        print(f"Connected {len(rooms)} synthetic clients", flush=True)
        track = rtc.LocalAudioTrack.create_audio_track("microphone", source)
        options = rtc.TrackPublishOptions(source=rtc.TrackSource.SOURCE_MICROPHONE)
        await publisher.publish_track(track, options)
        # Aperiodic, low-level test noise. No microphone, recording or playback.
        for _ in range(200):
            if len(listeners) == len(received):
                break
            await asyncio.sleep(0.05)
        print(f"Subscribed before first sample: {len(listeners)}/{len(received)}", flush=True)
        for _ in range(1200):
            data = struct.pack("<480h", *((v - 128) * 22 for v in os.urandom(480)))
            await source.capture_frame(rtc.AudioFrame(data, 48000, 1, 480))
            await asyncio.sleep(0.009)
            if all(signal.is_set() for signal in received):
                break
        await asyncio.sleep(0.5)
        print("Subscriptions",len(listeners),"streams with frames",len(samples),"stream errors",failures,flush=True)
        good = sum(signal.is_set() for signal in received)
        print(f"One published track, decoded samples on {good}/{len(received)} receivers", flush=True)
        assert good == len(received)
    finally:
        for task in listeners:
            task.cancel()
        await asyncio.gather(*(room.disconnect() for room in rooms), return_exceptions=True)
        await source.aclose()


if __name__ == "__main__":
    try:
        asyncio.run(asyncio.wait_for(main(json.load(sys.stdin)), timeout=115))
    except Exception as exc:
        print(type(exc).__name__, "in", exc.__traceback__.tb_lineno, file=sys.stderr)
        raise SystemExit(1)
