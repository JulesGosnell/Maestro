package maestro.orchestra.yaml

import com.fasterxml.jackson.core.JsonParser
import com.fasterxml.jackson.databind.DeserializationContext
import com.fasterxml.jackson.databind.JsonDeserializer
import com.fasterxml.jackson.databind.JsonNode
import com.fasterxml.jackson.databind.ObjectMapper
import com.fasterxml.jackson.databind.annotation.JsonDeserialize
import com.fasterxml.jackson.databind.node.ObjectNode

/** A selector written as on `tapOn`, with `timeout`, `then` and `label` beside its fields. */
@JsonDeserialize(using = YamlTapWhenReadyDeserializer::class)
data class YamlTapWhenReady(
    val selector: YamlElementSelectorUnion,
    val timeout: String? = null,
    val then: YamlTapResult? = null,
    val label: String? = null,
)

data class YamlTapResult(
    val visible: YamlElementSelectorUnion? = null,
    val notVisible: YamlElementSelectorUnion? = null,
)

class YamlTapWhenReadyDeserializer : JsonDeserializer<YamlTapWhenReady>() {

    override fun deserialize(parser: JsonParser, ctx: DeserializationContext): YamlTapWhenReady {
        val mapper = parser.codec as ObjectMapper
        val root: JsonNode = mapper.readTree(parser)
        if (root !is ObjectNode) return YamlTapWhenReady(selector = StringElementSelector(root.asText()))

        val timeout = root.remove("timeout")?.asText()
        val then = root.remove("then")?.let { mapper.convertValue(it, YamlTapResult::class.java) }
        val label = root.remove("label")?.asText()
        return YamlTapWhenReady(mapper.convertValue(root, YamlElementSelector::class.java), timeout, then, label)
    }
}
