from pathlib import Path
p=Path('librime_jni/rime_jni.cc');s=p.read_text();i=s.index('    bool deploy() {');j=s.index('    bool deploySchema(',i)
s=s[:i]+'''    bool deploy() {
        if (!rime || session_id_ || rime->is_maintenance_mode()) return false;
        rime::LoadModules(rime::kDeployerModules);
        return rime->deploy();
    }

'''+s[j:];p.write_text(s)
