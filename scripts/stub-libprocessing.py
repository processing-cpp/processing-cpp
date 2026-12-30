#!/usr/bin/env python3
"""Keep the OpenGL build compiling when Processing.cpp calls libprocessing directly.

Finds every processing_xxx( call in src/Processing.cpp and writes an empty
stand-in for each one into a marked block, used only when
CPPMODE_BACKEND_LIBPROCESSING is not defined (the calls sit behind
if (_backend), so they never run in the OpenGL build). For the libprocessing build
it writes a macro for each call into LibProcessingBackend.h that counts it, which is
how get() knows that something was drawn. Run before building;
build-cache.py does it automatically."""
import pathlib, re
p = pathlib.Path(__file__).resolve().parent.parent / "src" / "Processing.cpp"
s = p.read_text()
BEGIN, END = "// BEGIN CPPMODE LIBPROCESSING STUBS (generated)\n", "// END CPPMODE LIBPROCESSING STUBS\n"
anchor = "static inline void processing_image_scaled(uint64_t, uint64_t, float, float, float, float) {}\n"
s = re.sub(re.escape(BEGIN) + r".*?" + re.escape(END), "", s, flags=re.S)
manual = set(re.findall(r"static inline [\w:]+ (processing_\w+)\(", s))
used = sorted(set(re.findall(r"\b(processing_[a-z0-9_]+)\s*\(", s)) - manual)
block = BEGIN + "#ifndef CPPMODE_BACKEND_LIBPROCESSING\n" + "".join(
    f"template<class... A> inline uint64_t {n}(A&&...) {{ return 0; }}\n" for n in used) + "#endif\n" + END
if anchor not in s:
    print("stub-libprocessing: anchor line not found, nothing changed"); raise SystemExit(1)
s = s.replace(anchor, anchor + block, 1)
p.write_text(s)
print(f"stub-libprocessing: {len(used)} stand-ins for the OpenGL build")

lp = p.with_name("LibProcessingBackend.h")
b = lp.read_text()
BEGIN, END = "// BEGIN CPPMODE COUNTED CALLS (generated)\n", "// END CPPMODE COUNTED CALLS\n"
code = b[b.index(END):]
DRAWS = {"processing_" + n for n in ("arc", "circle", "ellipse", "end_shape", "image", "image_region", "image_scaled", "line",
                                     "model", "point", "quad", "rect", "square", "text", "text_box", "triangle")}
READS = {"processing_graphics_readback", "processing_check_error"}
calls = sorted(set(re.findall(r"\b(processing_[a-z0-9_]+)\s*\(", code + s)) - READS)
b = b[:b.index(BEGIN)] + BEGIN + "".join(
    f"#define {n}(...) (++lpCalls, {'lpDrawn = lpLightsUsed = true, ' if n in DRAWS else ''}{n}(__VA_ARGS__))\n" for n in calls) + code
lp.write_text(b)
print(f"stub-libprocessing: {len(calls)} counted calls for the libprocessing build")
