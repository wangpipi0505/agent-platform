package cn.agentplatform.engine.application;
import com.fasterxml.jackson.databind.JsonNode;
import java.util.regex.Pattern;
/** Explicit refresh of business data in chat. Pure conversation, writes and restatements retain their old path. */
final class FreshRead {
 private static final Pattern FRESH=Pattern.compile("当前|现在|最新|刷新|重新查|再查|current|latest|refresh",Pattern.CASE_INSENSITIVE);
 private static final Pattern READ=Pattern.compile("查|数量|总数|有几|多少|几条|待办|清单|统计|状态|count|list|status",Pattern.CASE_INSENSITIVE);
 private static final Pattern OTHER=Pattern.compile("不(?:用|必|需(?:要)?|要)(?:再|重新)?(?:查|调)|复述|改写|批准|同意|驳回|拒绝这|提交|创建|删除|修改|禁用|重置|无需(?:重新)?查|do not|approve|reject|create|delete|update",Pattern.CASE_INSENSITIVE);
 static boolean requested(String text){return FRESH.matcher(text).find()&&READ.matcher(text).find()&&!OTHER.matcher(text).find();}
 static boolean readOnly(JsonNode t){JsonNode x=t.path("execution");return x.path("readonly").asBoolean(false)&&x.has("sideEffect")&&!x.path("sideEffect").asBoolean(true);}
 static com.fasterxml.jackson.databind.node.ArrayNode restrictReplay(JsonNode config, JsonNode binding) {
    var selected = com.fasterxml.jackson.databind.node.JsonNodeFactory.instance.arrayNode();
    for (var tool : config.path("tools")) {
      if (tool.at("/execution/readonly").isBoolean() && tool.at("/execution/sideEffect").isBoolean()
          && readOnly(tool) && binding.path("code").isTextual() && binding.path("skillVersionId").isIntegralNumber()
          && binding.path("contractDigest").isTextual() && tool.path("code").equals(binding.path("code"))
          && tool.path("skillVersionId").asLong(-1)==binding.path("skillVersionId").asLong()
          && tool.path("contractDigest").equals(binding.path("contractDigest"))) selected.add(tool);
    }
    return selected;
 }
 private FreshRead(){}
}
