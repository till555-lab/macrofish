import sys, os, re, base64

path = sys.argv[1] if len(sys.argv) > 1 else "bundle.txt"
text = open(path, encoding="utf-8").read().replace("\r\n", "\n")
pattern = re.compile(r"^=== (FILE|FILE-B64|DELETE): (.+?) ===[ \t]*$", re.M)
matches = list(pattern.finditer(text))
if not matches:
    print("No markers found in", path)
    sys.exit(0)

for i, m in enumerate(matches):
    kind = m.group(1)
    rel = os.path.normpath(m.group(2).strip())
    start = m.end() + 1
    end = matches[i + 1].start() if i + 1 < len(matches) else len(text)
    body = text[start:end]

    if rel.startswith("..") or os.path.isabs(rel):
        print("skip unsafe path:", rel)
        continue
    if rel.replace("\\", "/").startswith(".github/"):
        print("skip (workflows are edited by hand):", rel)
        continue

    if kind == "DELETE":
        if os.path.isfile(rel):
            os.remove(rel)
            print("deleted", rel)
        continue

    folder = os.path.dirname(rel)
    if folder:
        os.makedirs(folder, exist_ok=True)
    if kind == "FILE":
        with open(rel, "w", encoding="utf-8", newline="\n") as f:
            f.write(body.rstrip("\n") + "\n")
    else:
        with open(rel, "wb") as f:
            f.write(base64.b64decode("".join(body.split())))
    print("wrote", rel)
