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
# Link JS, but opt in only in the disposable built-in test workspace.
p=Path('librime_jni/rime_jni.cc');s=p.read_text()
if 'rime_require_module_js' not in s:
    s=s.replace('extern void rime_require_module_t9();','extern void rime_require_module_js();\nextern void rime_require_module_t9();').replace('  rime_require_module_t9();','  rime_require_module_t9();\n  rime_require_module_js();')
    s=s.replace('        rime->setup(&traits);','''        static const char* standard[] = {"default", "lua", "predict", "octagram", "t9", nullptr};
        static const char* smoke[] = {"default", "lua", "predict", "octagram", "t9", "js", nullptr};
        const bool js_test = user_data_dir_.find("/cache/compiler/job-") != std::string::npos &&
            access((user_data_dir_ + "/.oime-js-test").c_str(), F_OK) == 0;
        traits.modules = js_test ? smoke : standard;
        rime->setup(&traits);''')
    p.write_text(s)
p=Path('librime/plugins/js/src/lib/js/runtime.cc');s=p.read_text();p.write_text(s.replace('    js_init_module_std(context_, "std");','').replace('    js_init_module_os(context_, "os");',''))
