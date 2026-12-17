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
patch('build.gradle.kts','versionName = concatVersion','versionName = "0.4-preview"')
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
