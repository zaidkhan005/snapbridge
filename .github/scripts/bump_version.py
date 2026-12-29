import pathlib
p = pathlib.Path("android-shutter/app/build.gradle.kts")
s = p.read_text()
s = s.replace('val snapbridgeVersionName = "1.8"', 'val snapbridgeVersionName = "1.9"')
p.write_text(s)
print("done")
