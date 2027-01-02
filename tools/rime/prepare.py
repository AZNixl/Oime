from pathlib import Path
p=Path('librime_jni/rime_jni.cc');s=p.read_text();i=s.index('    bool deploy() {');j=s.index('    bool deploySchema(',i)
s=s[:i]+'''    bool deploy() {
        if (!rime || session_id_ || rime->is_maintenance_mode()) return false;
        rime::LoadModules(rime::kDeployerModules);
        return rime->deploy();
    }

'''+s[j:];p.write_text(s)
s=p.read_text()
if 'RimeEngine_nativeEngineVersion' not in s:
    p.write_text(s+'''\nextern "C" JNIEXPORT jstring JNICALL Java_com_kingzcheung_xime_rime_RimeEngine_nativeEngineVersion(JNIEnv* env,jobject) {
  return env->NewStringUTF(rime_get_api()->get_version());
}\n''')
