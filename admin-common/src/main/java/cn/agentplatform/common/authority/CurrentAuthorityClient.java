package cn.agentplatform.common.authority;
import cn.agentplatform.common.Actor;
import java.time.Instant;
import java.util.*;

public interface CurrentAuthorityClient {
 default HttpCurrentAuthorityClient.GatewayEventsOpening beginGatewayPortalEvents(String originalPortalToken,String publicRunId,long effectiveCursor){throw AuthorityProtocol.denied();}
 default HttpCurrentAuthorityClient.PortalEventsChildAuthorization exchangePortalEventsChild(String originalPortalToken,GatewayPortalEventsResponse parent){throw AuthorityProtocol.denied();}
 /** Fixed gateway capability. Ordinary authorize/currentOnly implementations cannot project a session. */
 default HttpCurrentAuthorityClient.PortalSessionAuthorization portalSession(String originalPortalToken){
  throw new cn.agentplatform.common.PlatformException(503,"PORTAL_SESSION_UNAVAILABLE","门户会话能力尚未就绪");
 }
 ServiceTicket client(ServiceCall call);
 default IntegrationSource.Ticket issueIntegration(Map<String, Object> claims){throw AuthorityProtocol.denied();}
 default ServiceTicket exchangeIntegration(String token, ServiceCall call, String origin){throw AuthorityProtocol.denied();}
 ServiceTicket exchange(String subjectToken,ServiceCall call);
 /** Only the IAM gateway's original portal exchange can mint this short-lived local proof. */
 default HttpCurrentAuthorityClient.GatewayRunAuthorization exchangeGatewayPublishedRun(String originalPortalToken,ResourceBinding publishedRoot){
  throw AuthorityProtocol.denied();
 }
 default HttpCurrentAuthorityClient.GatewayObservationQueryAuthorization exchangeGatewayRunObservationQuery(String originalPortalToken,SubjectKey subject,String publicRunId){throw AuthorityProtocol.denied();}
 default HttpCurrentAuthorityClient.GatewayStatusAuthorization exchangeGatewayRunStatus(String originalPortalToken,ResourceBinding runSnapshot){throw AuthorityProtocol.denied();}
 ServiceTicket resume(DelegationRef delegation,ServiceCall call);
 ServiceTicket forward(VerifiedAuthority authority,ServiceCall call);
 default ServiceTicket forwardDocument(VerifiedAuthority authority, String action, DocumentToolkitInvocation invocation) {
  throw AuthorityProtocol.denied();
 }
 default ServiceTicket forwardDocumentPreview(VerifiedAuthority authority, String action, DocumentToolkitPreview preview) {
     throw AuthorityProtocol.denied();
 }
 default ServiceTicket forwardDocumentSelection(VerifiedAuthority authority, DocumentSkillSelection selection) {
     throw AuthorityProtocol.denied();
 }
 VerifiedAuthority authorize(String serviceTicket,ServiceCall call);
 default HttpCurrentAuthorityClient.RetainedAuthorization authorizeRetained(String serviceTicket,ServiceCall call){
  return HttpCurrentAuthorityClient.RetainedAuthorization.currentOnly(authorize(serviceTicket,call));
 }
 WorkloadAuthority authorizeWorkload(String serviceTicket,ServiceCall call);
 VerifiedAuthority approver(DelegationRef delegation,SubjectKey approver,ResourceBinding approval);
}
