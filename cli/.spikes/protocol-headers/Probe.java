import java.net.URI;
import java.net.http.*;
import java.time.Duration;
public class Probe {
  public static void main(String[] a) throws Exception {
    for (var version : new HttpClient.Version[]{HttpClient.Version.HTTP_2, HttpClient.Version.HTTP_1_1}) {
      var client = HttpClient.newBuilder().version(version).connectTimeout(Duration.ofSeconds(2)).build();
      var get = HttpRequest.newBuilder(URI.create("http://127.0.0.1:18080/api/state")).header("Authorization", "Bearer fake-token").timeout(Duration.ofSeconds(2)).GET().build();
      System.out.println(version + " GET -> " + client.send(get, HttpResponse.BodyHandlers.ofString()).statusCode());
      var post = HttpRequest.newBuilder(URI.create("http://127.0.0.1:18080/api/command")).header("Authorization", "Bearer fake-token").header("Content-Type", "application/json").timeout(Duration.ofSeconds(2)).POST(HttpRequest.BodyPublishers.ofString("{\"op\":\"stop\"}")).build();
      System.out.println(version + " POST -> " + client.send(post, HttpResponse.BodyHandlers.ofString()).statusCode());
    }
  }
}
