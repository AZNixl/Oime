package com.azime.input.core.rime

import com.kingzcheung.xime.rime.RimeEngine
import java.io.File

/** Synthetic private workspace. No user schema, keystrokes, network or external scripts. */
internal object JsSmoke {
    private const val schema="oime_js_probe"
    fun prepare(dir:File){
        check(dir.mkdirs())
        File(dir,".oime-js-test").writeText("1")
        File(dir,"default.yaml").writeText("config_version: '1.0'\nschema_list:\n  - schema: $schema\n")
        File(dir,"$schema.schema.yaml").writeText("""
            schema:
              schema_id: oime_js_probe
              name: Oime JS Probe
              version: '1.0'
            engine:
              processors: [ascii_composer, speller, selector, navigator, express_editor]
              segmentors: [ascii_segmentor, abc_segmentor, fallback_segmentor]
              translators: ["js_translator@oime_probe"]
            speller:
              alphabet: abcdefghijklmnopqrstuvwxyz
              auto_select: false
            menu:
              page_size: 5
        """.trimIndent()+"\n")
        val js=File(dir,"js/$schema");check(js.mkdirs())
        File(js,"oime_probe.js").writeText("""
            export function create() {
              return {
                *translate(input, segment) {
                  if (!input.startsWith('js') || input.length < 3) return;
                  const tail = input.slice(2);
                  const sum = Array.from(tail).reduce((a,c) => a+c.charCodeAt(0)-96,0);
                  yield {text:'Oime-'+tail.toUpperCase()+'-'+sum, comment:'JS'};
                }
              };
            }
        """.trimIndent())
    }
    fun verify(engine:RimeEngine){
        check(RimeEngine.isModuleRegistered("js")){"JS 未注册"}
        check(RimeEngine.isModuleRegistered("lua")){"Lua 未注册"}
        check(engine.getCurrentSchema()==schema){"测试方案未激活"}
        engine.setOption("ascii_mode",false)
        for((input,expected) in listOf("jsabc" to "Oime-ABC-6", "jsxyz" to "Oime-XYZ-75", "abc" to "")){
            engine.clearComposition()
            for(c in input) engine.processKeyAndGetResult(c.code,0)
            val candidates=engine.getCandidates().toList()
            if(expected.isEmpty()) check(candidates.none{it.startsWith("Oime-")}){"非触发码误响应"}
            else check(candidates.firstOrNull()==expected){"$input 未返回目标候选，数量=${candidates.size}"}
        }
        engine.clearComposition()
    }
}
