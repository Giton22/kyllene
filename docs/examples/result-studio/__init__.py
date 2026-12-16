"""Disposable Hermes gateway example. No network calls or model credentials required by the tool."""
import base64
import json
import secrets
import struct
import threading
import zlib


def swatch(name, rgb):
    def chunk(kind, data):
        return struct.pack(">I", len(data)) + kind + data + struct.pack(">I", zlib.crc32(kind + data))

    header = struct.pack(">IIBBBBB", 320, 180, 8, 2, 0, 0, 0)
    pixels = (b"\0" + bytes(rgb) * 320) * 180
    png = (b"\x89PNG\r\n\x1a\n" + chunk(b"IHDR", header)
           + chunk(b"IDAT", zlib.compress(pixels)) + chunk(b"IEND", b""))
    return {"name": name, "base64": base64.b64encode(png).decode("ascii")}


def register(ctx):
    results = {}
    lock = threading.Lock()

    def read(params, *, session_id, **kwargs):
        with lock:
            return results.get((session_id, params.get("id")))

    def paint(args, *, session_id=None, conversation_id=None, **kwargs):
        # The physical session can rotate on compression. Hermes supplies the direct chat key.
        conversation = conversation_id or session_id
        if not conversation:
            return json.dumps({"error": "This example needs a chat session."})
        job = secrets.token_hex(12)
        key = conversation, job
        blue = swatch("lake.png", (45, 112, 180))
        with lock:
            if len(results) >= 32:
                return json.dumps({"error": "Example full. Restart the disposable gateway."})
            results[key] = {"id": job, "revision": 1, "text": "Lake", "files": [blue]}

        def finish():
            gold = swatch("sun.png", (245, 180, 40))
            with lock:
                results[key] = {"id": job, "revision": 2, "text": "Lake and sun",
                                "files": [blue, gold], "final": True}
            ctx.emit_to_session(conversation, "chat_result.v1", {"id": job, "revision": 2})

        timer = threading.Timer(12, finish)
        timer.daemon = True
        timer.start()
        return json.dumps({"text": "Swatches started.", "kyllene_result_v1": job})

    ctx.register_rpc("chat_result.v1", read)
    ctx.register_tool("paint_swatches", "swatches", {
        "name": "paint_swatches", "description": "Make two sample colour swatches.",
        "parameters": {"type": "object", "properties": {}},
    }, paint)
