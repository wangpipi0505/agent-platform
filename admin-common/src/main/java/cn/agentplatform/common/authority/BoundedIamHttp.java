package cn.agentplatform.common.authority;

import cn.agentplatform.common.Json;
import cn.agentplatform.common.PlatformException;
import java.io.ByteArrayOutputStream;
import java.net.*;
import java.net.http.*;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.Flow;

/** Fixed deployment endpoints only. No discovery, redirects, retries, cookies or response cache. */
public final class BoundedIamHttp implements AutoCloseable {
    public static final int MAX_BYTES=64*1024;
    private final Set<URI> gets, posts;
    private static final org.slf4j.Logger LOG = org.slf4j.LoggerFactory.getLogger(BoundedIamHttp.class);
    private final URI tokenUri;
    private final int deadlineMs;
    private final HttpClient client;
    public BoundedIamHttp(AuthorityProperties config, boolean testProfile) {
        config.validate(testProfile);
        var a=Objects.requireNonNull(config.authority(),"IAM_CONFIG_REQUIRED");
        var allowed=new HashSet<URI>();allowed.add(URI.create(a.jwksUri()));
        if(config.portal()!=null && config.portal().enabled())allowed.add(URI.create(config.portal().jwksUri()));
        gets=Set.copyOf(allowed);posts=Set.of(URI.create(a.tokenUri()),URI.create(a.decisionUri()));
        tokenUri=URI.create(a.tokenUri());
        deadlineMs=a.readTimeoutMs();
        client=HttpClient.newBuilder().connectTimeout(Duration.ofMillis(a.connectTimeoutMs()))
                .followRedirects(HttpClient.Redirect.NEVER).build();
    }
    public byte[] get(URI uri){return request(uri,"GET",null,null,gets);}
    public byte[] postForm(URI uri,Map<String,String> fields){
        var encoded=new ArrayList<String>();
        fields.forEach((k,v)->encoded.add(URLEncoder.encode(k,StandardCharsets.UTF_8)+"="+URLEncoder.encode(v,StandardCharsets.UTF_8)));
        return request(uri,"POST",String.join("&",encoded).getBytes(StandardCharsets.UTF_8),"application/x-www-form-urlencoded",posts);
    }
    public byte[] postJson(URI uri,Object value){return request(uri,"POST",Json.write(value).getBytes(StandardCharsets.UTF_8),"application/json",posts);}
    /** Only the already validated token/decision destinations may receive workload credentials. */
    public byte[] postJsonAuthenticated(URI uri,Object value,String authorization){
        if(authorization==null || !authorization.startsWith("Basic ") || authorization.indexOf('\r')>=0 || authorization.indexOf('\n')>=0)
            throw new IllegalArgumentException("IAM_CLIENT_AUTH_INVALID");
        return request(uri,"POST",Json.write(value).getBytes(StandardCharsets.UTF_8),"application/json",posts,authorization);
    }
    private byte[] request(URI uri,String method,byte[] body,String contentType,Set<URI> allowed){
        return request(uri,method,body,contentType,allowed,null);
    }
    private byte[] request(URI uri,String method,byte[] body,String contentType,Set<URI> allowed,String authorization){
        if(!allowed.contains(uri))throw new IllegalArgumentException("IAM_ENDPOINT_NOT_CONFIGURED");
        if(body!=null && body.length>MAX_BYTES)throw new IllegalArgumentException("IAM_REQUEST_TOO_LARGE");
        var builder=HttpRequest.newBuilder(uri).timeout(Duration.ofMillis(deadlineMs)).header("Accept","application/json");
        if(contentType!=null)builder.header("Content-Type",contentType);
        if(authorization!=null)builder.header("Authorization",authorization);
        builder.method(method,body==null?HttpRequest.BodyPublishers.noBody():HttpRequest.BodyPublishers.ofByteArray(body));
        var subscriber=new LimitedBody();
        String hop = "GET".equals(method) ? "jwks" : tokenUri.equals(uri) ? "token" : "decision";
        String trace = cn.agentplatform.common.TraceContextFilter.current();
        long started = System.nanoTime();
        var upstreamStatus = new java.util.concurrent.atomic.AtomicInteger();
        var future=client.sendAsync(builder.build(),info->{
            upstreamStatus.set(info.statusCode());
            if(info.headers().firstValueAsLong("Content-Length").orElse(0)>MAX_BYTES)subscriber.reject(unavailable());
            else if(info.statusCode()!=200)subscriber.reject(rejected(info.statusCode()));
            return subscriber;
        });
        try {return future.get(deadlineMs,TimeUnit.MILLISECONDS).body();}
        catch(InterruptedException e){
            Thread.currentThread().interrupt();
            throw unavailableAt(hop, trace, started, upstreamStatus.get(), "interrupted");
        }
        catch(ExecutionException e){
            // reject(...) 抛出的判权结论必须原样上抛，否则 403/401 又会被折回“服务不可用”。
            if(e.getCause() instanceof PlatformException failure && failure.status()!=503) throw failure;
            throw unavailableAt(hop, trace, started, upstreamStatus.get(), e.getCause().getClass().getSimpleName());
        }
        catch(TimeoutException|CancellationException e){
            throw unavailableAt(hop, trace, started, upstreamStatus.get(), e.getClass().getSimpleName());
        }
        finally{subscriber.cancel();future.cancel(true);}
    }
    private PlatformException unavailableAt(String hop, String trace, long started, int status, String reason) {
        // Record bounded diagnostics only; bodies, credentials and endpoint URLs never enter logs.
        LOG.warn("IAM_HTTP_UNAVAILABLE trace={} hop={} upstreamStatus={} elapsedMs={} deadlineMs={} reason={}",
                trace, hop, status, TimeUnit.NANOSECONDS.toMillis(System.nanoTime()-started), deadlineMs, reason);
        return unavailable();
    }
    static PlatformException unavailable(){return new PlatformException(503,"IAM_AUTHORITY_UNAVAILABLE","可信授权服务暂不可用");}
    /**
     * 授权服务的否定回答必须与"服务不可用"区分：前者是确定性判权结果（调用方不该重试、也不该被当成依赖故障），
     * 后者才是可重试的基础设施问题。响应体不读取——判定只依据状态码，避免把服务端自由文本带进错误消息。
     */
    static PlatformException rejected(int status){
        return switch(status){
            case 400 -> new PlatformException(400,"IAM_AUTHORITY_REJECTED","可信授权服务拒绝了请求（400）");
            case 401 -> new PlatformException(401,"IAM_AUTHORITY_UNAUTHORIZED","调用方未被可信授权服务认证（401）");
            case 403 -> new PlatformException(403,"IAM_AUTHORITY_FORBIDDEN","可信授权服务拒绝了该调用（403）");
            case 409 -> new PlatformException(409,"IAM_AUTHORITY_CONFLICT","可信授权服务报告状态冲突（409）");
            default -> unavailable();
        };
    }
    /** Completion covers the full body; overflow/timeout cancels the active HTTP subscription. */
    private static final class LimitedBody implements HttpResponse.BodySubscriber<byte[]> {
        private final CompletableFuture<byte[]> done=new CompletableFuture<>();
        private final ByteArrayOutputStream bytes=new ByteArrayOutputStream();
        private Flow.Subscription subscription;
        public CompletionStage<byte[]> getBody(){return done;}
        public synchronized void onSubscribe(Flow.Subscription s){subscription=s;if(done.isDone())s.cancel();else s.request(1);}
        public synchronized void onNext(List<ByteBuffer> buffers){
            if(done.isDone())return;
            for(var buffer:buffers){
                if(buffer.remaining()>MAX_BYTES-bytes.size()){reject(unavailable());return;}
                byte[] piece=new byte[buffer.remaining()];buffer.get(piece);bytes.writeBytes(piece);
            }
            subscription.request(1);
        }
        public void onError(Throwable error){done.completeExceptionally(unavailable());}
        public synchronized void onComplete(){done.complete(bytes.toByteArray());}
        synchronized void reject(PlatformException failure){done.completeExceptionally(failure);cancel();}
        synchronized void cancel(){if(subscription!=null)subscription.cancel();if(!done.isDone())done.completeExceptionally(unavailable());}
    }
    @Override public void close(){client.close();}
}
