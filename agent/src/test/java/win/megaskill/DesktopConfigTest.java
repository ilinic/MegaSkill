package win.megaskill;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import java.nio.file.*;
import java.awt.Color;
import java.awt.Dimension;
import java.awt.Insets;
import java.awt.Point;
import java.awt.Rectangle;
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
 @Test void resolvesHiDpiTrayClickAndClampsMenuInsideWorkArea(){
  Rectangle primary=new Rectangle(0,0,1707,960);
  Rectangle secondary=new Rectangle(3840,0,1707,960);
  Insets taskbar=new Insets(0,0,48,0);
  Dimension menu=new Dimension(210,120);

  // PointerInfo logical coordinates take precedence over raw physical TrayIcon event coordinates (225% DPI).
  assertEquals(new Point(1387,935),DesktopTray.resolveClick(new Point(1387,935),3120,2104,primary,2.25,2.25));
  assertEquals(new Point(5227,935),DesktopTray.resolveClick(new Point(5227,935),6960,2104,secondary,2.25,2.25));

  // Without PointerInfo, out-of-bounds physical coordinates are scaled relative to monitor bounds origin.
  assertEquals(new Point(1387,935),DesktopTray.resolveClick(null,3120,2104,primary,2.25,2.25));
  assertEquals(new Point(5227,935),DesktopTray.resolveClick(null,6960,2104,secondary,2.25,2.25));
  // Already-logical coordinates inside monitor bounds are preserved untouched.
  assertEquals(new Point(1387,900),DesktopTray.resolveClick(null,1387,900,primary,2.25,2.25));

  // Menu opens above click at click x (not slammed to the right edge) when there is horizontal room.
  assertEquals(new Point(1387,792),DesktopTray.menuLocation(1387,935,primary,taskbar,menu));
  // Clicking near right edge clamps cleanly inside work area above taskbar, including on secondary monitor.
  assertEquals(new Point(1497,792),DesktopTray.menuLocation(1650,935,primary,taskbar,menu));
  assertEquals(new Point(5337,792),DesktopTray.menuLocation(5490,935,secondary,taskbar,menu));
 }
}
