# Rebuild finished chapters from their existing p*.wav workdirs:
# re-clean + re-stitch + re-master + re-embed manifest (no TTS synth).
# Usage: python scripts/rebuild_chapters.py "txt dir" "m4a out dir" name1 [name2...]
#   names are the .txt basenames, e.g. "CH.Book 6 18_ Clout"
import os
import sys

sys.path.insert(0, os.path.dirname(os.path.abspath(__file__)))
import miko_kitten_render as mk

def main():
    txt_dir, out_dir, *names = sys.argv[1:]
    os.makedirs(out_dir, exist_ok=True)
    for base in names:
        txt = os.path.join(txt_dir, base + ".txt")
        m4a = os.path.join(out_dir, base + ".m4a")
        title = base.replace("_", ":")
        print(f"\n=== {base}", flush=True)
        mk.rebuild(txt, m4a, title)

if __name__ == "__main__":
    main()
