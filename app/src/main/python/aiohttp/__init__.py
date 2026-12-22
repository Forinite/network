"""Stand-in for aiohttp (which needs native code). pytubefix imports it for its asynchronous API only; dl.py uses the normal one,
which goes through urllib and never touches this."""


class _Unavailable:
    def __init__(self, *a, **k):
        raise RuntimeError("aiohttp is not available here")


def __getattr__(name):
    if name.startswith("__"):
        raise AttributeError(name)
    return _Unavailable
