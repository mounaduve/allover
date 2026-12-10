#!/opt/homebrew/bin/python3.13
"""Spracherkennung für die Auto-App auf dem Mac (Whisper, whisper.cpp).

Holt fertige Aufnahmen vom Relay (rohes PCM, 16 kHz, 16 Bit, mono), erkennt sie mit
whisper-cli und liefert den Text zurück. Läuft dauerhaft als LaunchAgent
(de.duve.claude-auto-stt). Zugang aus ~/.claude/auto-relay.env.
"""
import json
import os
import subprocess
import tempfile
import time
import urllib.request
import wave

HOME = os.path.expanduser("~")
MODEL = os.path.join(HOME, ".claude/whisper/ggml-large-v3-turbo.bin")
VAD = os.path.join(HOME, ".claude/whisper/ggml-silero-v5.1.2.bin")
WHISPER = "/opt/homebrew/bin/whisper-cli"
# Die letzten Aufnahmen bleiben lokal liegen, um Aussetzer (halbe Sätze, fehlender Anfang) nachhören zu können
KEEP_DIR = os.path.join(HOME, ".claude/auto-audio")
KEEP_COUNT = 40


def env() -> dict:
    out = {}
    with open(os.path.join(HOME, ".claude/auto-relay.env")) as f:
        for line in f:
            line = line.strip()
            if "=" in line and not line.startswith("#"):
                k, v = line.split("=", 1)
                out[k.removeprefix("export ").strip()] = v.strip().strip('"').strip("'")
    return out


E = env()
URL = E["AUTO_RELAY_URL"].rstrip("/")
AUTH = {"Authorization": f"Bearer {E['AUTO_MAC_TOKEN']}"}


def log(msg: str) -> None:
    print(time.strftime("%H:%M:%S"), msg, flush=True)


def fetch():
    req = urllib.request.Request(f"{URL}/api/mac/stt?wait=25", headers=AUTH)
    with urllib.request.urlopen(req, timeout=40) as r:
        if r.status == 204:
            return None
        return int(r.headers["X-Job"]), r.read()


def deliver(job: int, text: str | None = None, error: str | None = None) -> None:
    body = json.dumps({"text": text, "error": error}).encode()
    req = urllib.request.Request(f"{URL}/api/mac/stt/{job}", data=body, method="POST",
                                 headers={**AUTH, "Content-Type": "application/json"})
    urllib.request.urlopen(req, timeout=20).read()


def transcribe(pcm: bytes) -> str:
    with tempfile.TemporaryDirectory() as d:
        wav = os.path.join(d, "a.wav")
        with wave.open(wav, "wb") as w:
            w.setnchannels(1); w.setsampwidth(2); w.setframerate(16000)
            w.writeframes(pcm)
        r = subprocess.run(
            # VAD überspringt Pausen; ohne sie erfindet Whisper in Stille gern Sätze („Untertitel im Auftrag …“)
            [WHISPER, "-m", MODEL, "-l", "de", "-nt", "-np", "-sns", "--vad", "-vm", VAD, "-f", wav, "-otxt", "-of", os.path.join(d, "out")],
            capture_output=True, text=True, timeout=600,
        )
        if r.returncode != 0:
            raise RuntimeError(r.stderr.strip()[-300:] or f"whisper-cli Code {r.returncode}")
        with open(os.path.join(d, "out.txt")) as f:
            return " ".join(line.strip() for line in f if line.strip())


def keep(job: int, pcm: bytes, text: str) -> None:
    """Aufnahme und erkannten Text ablegen; nur die letzten KEEP_COUNT bleiben."""
    try:
        os.makedirs(KEEP_DIR, exist_ok=True)
        base = os.path.join(KEEP_DIR, f"{time.strftime('%Y%m%d-%H%M%S')}-{job}")
        with wave.open(base + ".wav", "wb") as w:
            w.setnchannels(1); w.setsampwidth(2); w.setframerate(16000)
            w.writeframes(pcm)
        with open(base + ".txt", "w") as f:
            f.write(text)
        wavs = sorted(f for f in os.listdir(KEEP_DIR) if f.endswith(".wav"))
        for old in wavs[:-KEEP_COUNT]:
            for ext in (".wav", ".txt"):
                try:
                    os.remove(os.path.join(KEEP_DIR, old[:-4] + ext))
                except FileNotFoundError:
                    pass
    except Exception as e:
        log(f"Ablegen fehlgeschlagen: {e}")


def main() -> None:
    log("bereit")
    while True:
        try:
            got = fetch()
        except Exception as e:  # Relay kurz weg, Netz weg, Mac aufgewacht
            log(f"Abholen fehlgeschlagen: {e}")
            # 404: Relay kennt die Erkennung (noch) nicht – selten nachfragen
            time.sleep(60 if getattr(e, "code", None) == 404 else 5)
            continue
        if not got:
            continue
        job, pcm = got
        t = time.time()
        try:
            text = transcribe(pcm)
            deliver(job, text=text)
            secs = len(pcm) / 32000
            rate = len(text) / secs if secs else 0
            # Normal sind 12–16 Zeichen pro Sekunde; deutlich weniger heißt: Teile der Aufnahme fehlen im Text
            warn = "  ← WENIG TEXT" if secs > 10 and rate < 7 else ""
            log(f"Auftrag {job}: {secs:.0f} s Audio in {time.time() - t:.1f} s, {len(text)} Zeichen ({rate:.1f}/s){warn}")
            keep(job, pcm, text)
        except Exception as e:
            log(f"Auftrag {job} fehlgeschlagen: {e}")
            try:
                deliver(job, error=str(e)[:900])
            except Exception:
                pass


if __name__ == "__main__":
    main()
