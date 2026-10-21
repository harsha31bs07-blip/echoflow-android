package com.echoflow.app.llm

import com.echoflow.app.voice.TtsPolicy
import org.junit.jupiter.api.Test
import java.io.File
import kotlin.test.assertEquals
import kotlin.test.assertFalse

internal class LogPrivacyTest {
    @Test fun `speech diagnostic text never contains the utterance even in debug`() {
        assertEquals("<19 chars>", TtsPolicy.shown("private spoken text"))
        assertEquals("<0 chars>", TtsPolicy.shown(null))
    }

    @Test fun `known command recovery and slot logging leaks stay removed`() {
        val sources = File("src/main/kotlin/com/echoflow/app")
        val unsafe = listOf("utterance: \$text", "llm=\$llm", "say: \$text", "ask: \$question", "choices=\$choices",
            "no answer: \$lastError", ": \$advice", "no live node for \$action", "text=\${event.text}",
            "desc=\${event.contentDescription}", "'\${snap.elements[index].label}'", "dropped=\${result.dropped}")
        for (file in sources.walkTopDown().filter { it.extension == "kt" }) {
            val text = file.readText()
            for (pattern in unsafe) assertFalse(text.contains(pattern), "Content-bearing diagnostic in ${file.name}")
        }
    }
}
