"""极简 class 文件解析：类名/字段/方法签名/常量池字符串。"""
import struct
import sys
import zipfile


class CF:
    def __init__(self, data: bytes):
        self.d = data
        assert data[:4] == b"\xca\xfe\xba\xbe", "not a class file"
        self.p = 8
        self.cp_count = struct.unpack_from(">H", data, self.p)[0]
        self.p += 2
        self.cp = [None] * self.cp_count
        i = 1
        while i < self.cp_count:
            tag = data[self.p]
            self.p += 1
            if tag == 1:  # Utf8
                ln = struct.unpack_from(">H", data, self.p)[0]
                self.p += 2
                self.cp[i] = ("utf8", data[self.p:self.p + ln].decode("utf-8", "replace"))
                self.p += ln
            elif tag in (7, 8, 16, 19, 20):
                self.cp[i] = (tag, struct.unpack_from(">H", data, self.p)[0])
                self.p += 2
            elif tag in (3, 4):
                self.cp[i] = (tag, struct.unpack_from(">i", data, self.p)[0])
                self.p += 4
            elif tag in (5, 6):
                self.cp[i] = (tag, struct.unpack_from(">q", data, self.p)[0])
                self.p += 8
                i += 1
            elif tag in (9, 10, 11, 12, 17, 18):
                self.cp[i] = (tag, struct.unpack_from(">HH", data, self.p))
                self.p += 4
            elif tag == 15:
                self.cp[i] = (tag, struct.unpack_from(">BH", data, self.p))
                self.p += 3
            else:
                raise ValueError(f"bad tag {tag} at {self.p}")
            i += 1
        self.access = struct.unpack_from(">H", data, self.p)[0]
        self.p += 2
        self.this = self._class_name(struct.unpack_from(">H", data, self.p)[0])
        self.p += 2
        self.super = self._class_name(struct.unpack_from(">H", data, self.p)[0])
        self.p += 2
        n_if = struct.unpack_from(">H", data, self.p)[0]
        self.p += 2
        self.interfaces = []
        for _ in range(n_if):
            self.interfaces.append(self._class_name(struct.unpack_from(">H", data, self.p)[0]))
            self.p += 2
        self.fields = self._members()
        self.methods = self._members()
        n_attr = struct.unpack_from(">H", data, self.p)[0]
        self.p += 2
        self.attrs = []
        for _ in range(n_attr):
            an = self.cp[struct.unpack_from(">H", data, self.p)[0]][1]
            self.p += 2
            ln = struct.unpack_from(">I", data, self.p)[0]
            self.p += 4
            self.attrs.append((an, data[self.p:self.p + ln]))
            self.p += ln

    def _class_name(self, idx):
        return self.cp[self.cp[idx][1]][1] if idx else None

    def _members(self):
        out = []
        n = struct.unpack_from(">H", self.d, self.p)[0]
        self.p += 2
        for _ in range(n):
            acc, ni, di, ac = struct.unpack_from(">HHHH", self.d, self.p)
            self.p += 8
            attrs = []
            for _ in range(ac):
                an = self.cp[struct.unpack_from(">H", self.d, self.p)[0]][1]
                self.p += 2
                ln = struct.unpack_from(">I", self.d, self.p)[0]
                self.p += 4
                attrs.append((an, self.d[self.p:self.p + ln]))
                self.p += ln
            out.append({
                "access": acc,
                "name": self.cp[ni][1],
                "desc": self.cp[di][1],
                "attrs": attrs,
            })
        return out

    def strings(self):
        return [v[1] for v in self.cp if v and v[0] == "utf8"]

    def utf8(self, s):
        return any(v and v[0] == "utf8" and v[1] == s for v in self.cp)


def load(path_or_jar, entry=None):
    if entry is None:
        with open(path_or_jar, "rb") as f:
            return CF(f.read())
    z = zipfile.ZipFile(path_or_jar)
    return CF(z.read(entry))


def flags(acc):
    names = []
    for bit, n in [(0x0001, "public"), (0x0002, "private"), (0x0004, "protected"),
                   (0x0008, "static"), (0x0010, "final"), (0x0020, "synchronized"),
                   (0x0040, "volatile/bridge"), (0x0080, "transient/varargs"),
                   (0x0100, "native"), (0x0200, "interface"), (0x0400, "abstract"),
                   (0x0800, "strict"), (0x1000, "synthetic"), (0x2000, "annotation"),
                   (0x4000, "enum")]:
        if acc & bit:
            names.append(n)
    return " ".join(names)


def dump(cf, show_strings=False):
    print(f"class {cf.this}  extends {cf.super}  [{flags(cf.access)}]")
    print("-- fields")
    for f in cf.fields:
        print(f"   {flags(f['access']):28} {f['desc']:40} {f['name']}")
    print("-- methods")
    for m in cf.methods:
        print(f"   {flags(m['access']):28} {m['desc']:70} {m['name']}")
    if show_strings:
        print("-- strings")
        for s in cf.strings():
            print("   ", repr(s))


if __name__ == "__main__":
    jar = r"C:\Program Files (x86)\Steam\steamapps\common\Salt Player for Windows\app\ffmpeg-x64.dll"
    arg = sys.argv[1]
    entry = arg if arg.endswith(".class") else arg.replace(".", "/") + ".class"
    cf = load(jar, entry)
    dump(cf, show_strings="--strings" in sys.argv)
