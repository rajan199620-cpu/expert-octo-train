from .base import SAMPLE_RATE, Engine, EngineError, Line

ENGINES = {
    "elevenlabs": "narrator.engines.elevenlabs:ElevenLabsEngine",
    "gemini": "narrator.engines.gemini:GeminiEngine",
    "openai": "narrator.engines.openai_tts:OpenAIEngine",
    "kokoro": "narrator.engines.kokoro_engine:KokoroEngine",
}


def get_engine(name: str) -> Engine:
    import importlib
    if name not in ENGINES:
        raise SystemExit(f"Unknown engine '{name}'. Choose from: {', '.join(ENGINES)}")
    mod, cls = ENGINES[name].split(":")
    eng = getattr(importlib.import_module(mod), cls)()
    try:
        eng.check()
    except EngineError as e:
        raise SystemExit(f"[{name}] {e}")
    return eng


__all__ = ["SAMPLE_RATE", "Engine", "EngineError", "Line", "ENGINES", "get_engine"]
