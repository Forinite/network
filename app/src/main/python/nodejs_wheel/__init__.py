"""Stand-in for the real nodejs-wheel package, which has no Android build. pytubefix imports it at start-up only for features that
need Node.js (sign-in tricks and some older YouTube clients); the Android VR client that dl.py uses never calls Node."""
