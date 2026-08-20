import struct, sys, os

# Layer framing per Resource.load(): "Haven Resource 1", uint16 ver,
# then repeating [NUL-terminated type string][int32 len][data].
SIG = b"Haven Resource 1"

def cstr(b, i):
    j = b.index(b"\0", i)
    return b[i:j].decode("latin-1"), j + 1

def layers(data):
    i = data.index(SIG) + len(SIG)
    ver = struct.unpack_from("<H", data, i)[0]
    i += 2
    out = []
    while i < len(data):
        try:
            t, i = cstr(data, i)
            ln = struct.unpack_from("<i", data, i)[0]
            i += 4
            if ln < 0 or i + ln > len(data):
                break
            out.append((t, data[i:i + ln]))
            i += ln
        except (ValueError, struct.error):
            break
    return ver, out

def main(path, outdir):
    data = open(path, "rb").read()
    ver, ls = layers(data)
    print("resource version %d, %d layers" % (ver, len(ls)))
    os.makedirs(outdir, exist_ok=True)
    for t, d in ls:
        if t != "code":
            print("  layer %-12s %6d bytes" % (t, len(d)))
            continue
        # Code layer: [NUL-terminated class name][remaining bytes = class file]
        name, j = cstr(d, 0)
        cls = d[j:]
        # class files start with CAFEBABE
        assert cls[:4] == b"\xca\xfe\xba\xbe", (name, cls[:8].hex())
        fn = os.path.join(outdir, name.split(".")[-1] + ".class")
        open(fn, "wb").write(cls)
        print("  code  %-34s -> %s (%d bytes)" % (name, fn, len(cls)))

main(sys.argv[1], sys.argv[2])
