import pathlib
p = pathlib.Path("android-shutter/RELEASE_NOTES.txt")
s = p.read_text()
new = "Version 1.9: the shutter button can now be dragged anywhere on the screen.\n" + s
p.write_text(new)
print("done")
