package cn.agentplatform.engine.application;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
/** Bind the declared approval intent to the frozen user input before registering or hashing the tool arguments. */
final class DeclaredActionInputs {
 private DeclaredActionInputs(){}
 static JsonNode bind(JsonNode tool,JsonNode inputs,JsonNode args){
  String key=tool.at("/execution/approval/businessIntentInput").asText("");
  if(!key.matches("[A-Za-z_][A-Za-z0-9_]{0,63}") || !args.isObject())return args;
  JsonNode schema=tool.path("contract").path("inputSchema");if(!schema.isObject())schema=tool.path("inputSchema");
  if(!"string".equals(schema.path("properties").path(key).path("type").asText()))return args;
  JsonNode fixed=inputs.path(key);
  if(!fixed.isTextual() || !fixed.asText().matches("[A-Za-z0-9._:-]{1,128}"))return args;
  ObjectNode result=args.deepCopy();result.set(key,fixed);return result;
 }
}
