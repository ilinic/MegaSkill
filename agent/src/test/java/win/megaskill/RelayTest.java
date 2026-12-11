package win.megaskill;
import org.junit.jupiter.api.Test;
import java.net.URI;
import java.net.http.*;
import java.util.*;
import java.util.concurrent.CompletionException;
import javax.net.ssl.SSLSession;
import static org.junit.jupiter.api.Assertions.*;
class RelayTest {
 static HttpResponse<Object> response(int status){
  return new HttpResponse<>(){
   public int statusCode(){return status;}
   public HttpRequest request(){return HttpRequest.newBuilder(URI.create("https://example.org/relay")).build();}
   public Optional<HttpResponse<Object>> previousResponse(){return Optional.empty();}
   public HttpHeaders headers(){return HttpHeaders.of(Map.of(),(a,b)->true);}
   public Object body(){return null;}
   public Optional<SSLSession> sslSession(){return Optional.empty();}
   public URI uri(){return URI.create("https://example.org/relay");}
   public HttpClient.Version version(){return HttpClient.Version.HTTP_1_1;}
  };
 }
 @Test void refusedCredentialIsRecognisedThroughJdkWrapping(){
  // Shape produced by the JDK: CompletionException -> WebSocketHandshakeException -> internal CheckFailedException.
  var handshake=new WebSocketHandshakeException(response(401));handshake.initCause(new RuntimeException("Unexpected HTTP response status code 401"));
  assertEquals(401,Relay.handshakeStatus(new CompletionException(handshake)));
  assertEquals(403,Relay.handshakeStatus(new WebSocketHandshakeException(response(403))));
  assertEquals(-1,Relay.handshakeStatus(new CompletionException(new java.io.IOException("connection reset"))));
 }
}
