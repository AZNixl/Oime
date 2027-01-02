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
p=Path('CMakeLists.txt');s=p.read_text()
if 'OIME_BOOST_HEADERS' not in s:
    p.write_text(s.replace('include(Rime)','''file(GLOB OIME_BOOST_HEADERS "${CMAKE_SOURCE_DIR}/boost/libs/*/include" "${CMAKE_SOURCE_DIR}/boost/libs/numeric/*/include")
include_directories(SYSTEM ${OIME_BOOST_HEADERS})
include(Rime)'''))
