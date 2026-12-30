import numpy as np, subprocess, struct, json
SR = 44100
STEMS = ["drums", "bass", "other", "vocals"]

def load(path):
    """qualquer audio -> float32 [2, n] em 44,1 kHz"""
    raw = subprocess.run(["ffmpeg", "-v", "error", "-i", path, "-f", "f32le", "-ac", "2", "-ar", str(SR), "-"], capture_output=True, check=True).stdout
    return np.frombuffer(raw, np.float32).reshape(-1, 2).T.copy()

def save(path, x):
    codec = ["-c:a", "flac", "-sample_fmt", "s32"] if path.endswith(".flac") else ["-c:a", "pcm_f32le"]
    subprocess.run(["ffmpeg", "-v", "error", "-y", "-f", "f32le", "-ar", str(SR), "-ac", "2", "-i", "-", *codec, path],
                   input=np.ascontiguousarray(x.T, np.float32).tobytes(), check=True)

def a_beats():
    b = open("beats.bin", "rb").read()
    v = np.array(struct.unpack(">%dd" % (len(b) // 8), b))
    m = json.load(open("meta.json"))
    return v, int(m["down"])

def db(x):
    return 20 * np.log10(np.sqrt(np.mean(np.square(x))) + 1e-9)
