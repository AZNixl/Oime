"""Check JNI names, not signatures or runtime behavior."""
from pathlib import Path
import sys,re
expected=set(re.findall(r'external fun (\w+)',Path(sys.argv[1]).read_text()))
if len(expected)!=53: raise SystemExit('review changed Kotlin JNI interface')
for arg in sys.argv[2:]:
 data=Path(arg).read_bytes()
 found={m.decode() for m in re.findall(rb'Java_com_kingzcheung_xime_rime_RimeEngine_(\w+)',data)}
 missing=expected-found
 if missing:raise SystemExit('Missing JNI names: '+str(sorted(missing)))
 print(Path(arg).name,len(expected),'JNI names found')
