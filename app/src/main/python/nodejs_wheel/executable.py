ROOT_DIR = ""


def node(*args, **kwargs):
    raise RuntimeError("Node.js is not available on this device")


def npm(*args, **kwargs):
    raise RuntimeError("Node.js is not available on this device")


def npx(*args, **kwargs):
    raise RuntimeError("Node.js is not available on this device")
