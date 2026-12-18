# SPDX-License-Identifier: AGPL-3.0-or-later
from pathlib import Path
import shutil
import sys
base=Path(sys.argv[1]).resolve()
overlay=Path(__file__).resolve().parent
app=base/'android-native/app'
java=app/'src/main/java'
def patch(path,old,new):
    p=app/path
    s=p.read_text()
    assert s.count(old)==1,(str(p),old)
    p.write_text(s.replace(old,new))
shutil.copytree(overlay.parent/'app/src/main/java/com',java/'com',dirs_exist_ok=True)
shutil.copy2(overlay/'BatchActivity.kt',java/'app/concat/editor/BatchActivity.kt')
patch('build.gradle.kts','applicationId = "app.concat.editor"','applicationId = "com.aistudio.concat"')
patch('build.gradle.kts','versionName = concatVersion','versionName = "0.4.2-preview"')
patch('src/main/AndroidManifest.xml','android:label="Concat"','android:label="AI Studio" android:allowBackup="false"')
patch('src/main/AndroidManifest.xml','        <service','        <activity android:name=".BatchActivity" android:exported="false" />\n        <activity android:name="com.aistudio.local.StudioActivity" android:exported="false" />\n        <service')
# Keep native editor; add home screen actions only when no project is open.
p=java/'app/concat/editor/MainActivity.kt'
s=p.read_text()
s=s.replace('import android.content.Context','import android.content.Context\nimport android.content.Intent\nimport androidx.compose.foundation.layout.Column\nimport androidx.compose.foundation.layout.Row\nimport androidx.compose.foundation.layout.fillMaxSize\nimport androidx.compose.foundation.layout.weight\nimport androidx.compose.foundation.layout.statusBarsPadding\nimport androidx.compose.ui.Modifier\nimport androidx.compose.material3.TextButton\nimport androidx.compose.material3.Text')
old='''                    ProjectsScreen(
                        onOpen = { project, startTool ->
                            session += 1
                            tool = startTool
                            open = project
                        },
                        onSettings = { settings = true },
                    )'''
new='''                    Column(Modifier.fillMaxSize()) {
                        Row(Modifier.statusBarsPadding()) {
                            TextButton(onClick = { startActivity(Intent(this@MainActivity, BatchActivity::class.java)) }) { Text("批量剪辑") }
                            TextButton(onClick = { startActivity(Intent().setClassName(packageName, "com.aistudio.local.StudioActivity")) }) { Text("AI 工具 / API") }
                        }
                        androidx.compose.foundation.layout.Box(Modifier.weight(1f)) {
                            ProjectsScreen(
                                onOpen = { project, startTool ->
                                    session += 1
                                    tool = startTool
                                    open = project
                                },
                                onSettings = { settings = true },
                            )
                        }
                    }'''
assert s.count(old)==1
# Do not depend on onNewIntent: batch activity starts a fresh editor instance.
p.write_text(s.replace(old,new).replace('import androidx.compose.foundation.layout.weight\n',''))
p=java/'app/concat/editor/BatchActivity.kt'
p.write_text(p.read_text().replace('.addFlags(Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_NEW_TASK)',''))

# Explicitly include legacy Java sources in the Android main source set.
patch('build.gradle.kts','getByName("main") {','getByName("main") {\n            java.srcDir("src/main/java")')
assert (java/'com/aistudio/local/StudioActivity.java').is_file()
assert (java/'com/aistudio/local/MainActivity.java').is_file()

# V0.4 workspace owns the launcher; native editor remains an internal tool.
shutil.copy2(overlay/'WorkspaceActivity.kt',java/'app/concat/editor/WorkspaceActivity.kt')
p=app/'src/main/AndroidManifest.xml'
s=p.read_text()
start=s.index('            <intent-filter>')
end=s.index('            </intent-filter>',start)+len('            </intent-filter>')
launcher=s[start:end]
s=s[:start]+s[end:]
s=s.replace('        <activity android:name=".BatchActivity"', '        <activity android:name=".WorkspaceActivity" android:exported="true">\n'+launcher+'\n        </activity>\n        <activity android:name=".BatchActivity"')
s=s.replace('android:name=".MainActivity"\n            android:exported="true"','android:name=".MainActivity"\n            android:exported="false"')
p.write_text(s)

shutil.copy2(overlay/'HardwareActivity.kt',java/'app/concat/editor/HardwareActivity.kt')
p=app/'src/main/AndroidManifest.xml'
s=p.read_text().replace('        <activity android:name=".WorkspaceActivity"', '        <activity android:name=".HardwareActivity" android:exported="false" />\n        <activity android:name=".WorkspaceActivity"')
p.write_text(s)
# Local vector icons, original paths inspired by standard outline icon conventions.
icons={
'home':'M3,10 L12,3 L21,10 V21 H15 V14 H9 V21 H3 Z',
'store':'M3,9 L5,3 H19 L21,9 V12 H3 Z M5,12 V21 H19 V12 M9,21 V15 H15 V21',
'activity':'M2,12 H6 L9,4 L15,20 L18,12 H22',
'cpu':'M6,6 H18 V18 H6 Z M9,9 H15 V15 H9 Z M9,2 V6 M15,2 V6 M9,18 V22 M15,18 V22 M2,9 H6 M2,15 H6 M18,9 H22 M18,15 H22',
'settings':'M12,3 L15,5 L18,5 L19,9 L22,12 L19,15 L18,19 L15,19 L12,21 L9,19 L6,19 L5,15 L2,12 L5,9 L6,5 L9,5 Z M12,9 A3,3 0 1,0 12,15 A3,3 0 1,0 12,9'
}
res=app/'src/main/res/drawable'
res.mkdir(parents=True,exist_ok=True)
for name,d in icons.items():
    (res/f'studio_{name}.xml').write_text(f'<vector xmlns:android="http://schemas.android.com/apk/res/android" android:width="24dp" android:height="24dp" android:viewportWidth="24" android:viewportHeight="24"><path android:pathData="{d}" android:fillColor="#00000000" android:strokeColor="#FFFFFFFF" android:strokeWidth="1.8" android:strokeLineCap="round" android:strokeLineJoin="round"/></vector>')
