package win.megaskill;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import java.nio.file.*;
import java.awt.Color;
import static org.junit.jupiter.api.Assertions.*;
class DesktopConfigTest {
 @TempDir Path home;
 @Test void validatesPairingAndWritesConfig()throws Exception{
  String token="12345678-1234-1234-1234-123456789abc".repeat(2);
  assertThrows(IllegalArgumentException.class,()->Main.savePair(home,"http://example.org",token));
  assertThrows(IllegalArgumentException.class,()->Main.savePair(home,"https://example.org/path",token));
  assertThrows(IllegalArgumentException.class,()->Main.savePair(home,Main.DEFAULT_GATEWAY,"-".repeat(72)));
  assertFalse(Files.exists(home.resolve("pair.json")));
  Main.savePair(home,Main.DEFAULT_GATEWAY+"/",token);
  var p=Main.JSON.readTree(Files.readString(home.resolve("pair.json")));
  assertEquals(Main.DEFAULT_GATEWAY,p.path("origin").asText());assertEquals(token,p.path("token").asText());
 }
 @Test void drawsTrayIconWithoutDisplay(){
  var icon=DesktopTray.image(Color.GREEN);assertEquals(32,icon.getWidth());assertEquals(32,icon.getHeight());assertEquals(Color.GREEN.getRGB(),icon.getRGB(25,25));
 }
 @Test void maskIsNotAReplacementCredential(){
  char[] mask=DesktopTray.SAVED_CREDENTIAL_MASK.toCharArray();
  assertTrue(DesktopTray.reuseSavedCredential(true,mask));
  assertFalse(DesktopTray.reuseSavedCredential(false,mask));
  assertFalse(DesktopTray.reuseSavedCredential(true,"replacement".toCharArray()));
 }
}
