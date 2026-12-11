package cn.agentplatform.engine.application;
import cn.agentplatform.common.Digest;
import cn.agentplatform.common.Json;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.util.List;
/** Reserve an operation reference in frozen inputs. Only the declared, authorised write can bind it to parameters at PREPARE. */
final class ManagedTurnIntent {
 private ManagedTurnIntent(){}
 static JsonNode freeze(JsonNode snapshot,JsonNode body,String app,String session,String tenant,String principal){
  if(!"per-operation".equals(body.path("assistantIntentMode").asText()))return body;
  JsonNode config=snapshot.path("config"); ObjectNode result=null;
  for(JsonNode tool:config.path("tools")){
   var execution=tool.path("execution");var approval=execution.path("approval");
   String key=approval.path("businessIntentInput").asText("");
   if(!execution.path("sideEffect").asBoolean(false)||!key.matches("[A-Za-z_][A-Za-z0-9_]{0,63}")||body.path("inputs").has(key))continue;
   JsonNode schema=tool.at("/contract/inputSchema");if(!schema.isObject())schema=tool.path("inputSchema");
   if(!"string".equals(schema.path("properties").path(key).path("type").asText()))continue;
   boolean required=false;for(var r:schema.path("required"))if(key.equals(r.asText()))required=true;
   if(required)continue;
   for(var field:config.path("inputs")){
    if(!key.equals(field.path("name").asText())||!"STRING".equalsIgnoreCase(field.path("type").asText())
        || field.path("required").asBoolean(true)||field.has("default")||"manual".equals(field.path("businessIntentMode").asText()))continue;
    String value="aiop_"+Digest.sha256(Json.canonical(List.of("TURN_INTENT_V1",tenant,principal,app,session,body.path("requestId").asText(),key))).substring(0,48);
    if(result==null)result=body.deepCopy();
    ((ObjectNode)result.path("inputs")).put(key,value);
   }
  }
  return result==null?body:result;
 }
}
