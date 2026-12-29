import pathlib
p = pathlib.Path("android-shutter/app/src/main/res/layout/activity_main.xml")
s = p.read_text()

old = '''            <View
                android:id="@+id/shutterButton"
                android:layout_width="84dp"
                android:layout_height="84dp"
                android:layout_gravity="center"
                android:background="@drawable/bg_shutter"
                android:clickable="true"
                android:contentDescription="@string/shutter_description"
                android:elevation="8dp"
                android:focusable="true"
                android:foreground="?android:attr/selectableItemBackgroundBorderless" />
'''
assert old in s, "old block not found"
s = s.replace(old, "")

marker = '    <LinearLayout\n        android:id="@+id/permissionPanel"'
new_block = '''    <View
        android:id="@+id/shutterButton"
        android:layout_width="84dp"
        android:layout_height="84dp"
        android:layout_gravity="bottom|center_horizontal"
        android:layout_marginBottom="100dp"
        android:background="@drawable/bg_shutter"
        android:clickable="true"
        android:contentDescription="@string/shutter_description"
        android:elevation="8dp"
        android:focusable="true"
        android:foreground="?android:attr/selectableItemBackgroundBorderless" />

'''
assert marker in s, "marker not found"
s = s.replace(marker, new_block + marker, 1)

p.write_text(s)
print("done")
