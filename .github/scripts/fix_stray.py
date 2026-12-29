import pathlib
p = pathlib.Path("android-shutter/app/src/main/java/com/snapbridge/shutter/MainActivity.kt")
text = p.read_text()
text = text.replace('    @SuppressLint("WakelockTimeout")\n', '')
p.write_text(text)
print("done")
