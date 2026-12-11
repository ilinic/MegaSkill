package win.megaskill;

import java.awt.*;
import java.awt.image.BufferedImage;
import java.net.URI;
import java.nio.file.*;
import java.util.Map;
import java.util.concurrent.atomic.AtomicReference;
import javax.swing.*;
import com.fasterxml.jackson.databind.JsonNode;

/**
 * System tray; the same JVM owns the index, MCP and gateway connection.
 * The menu is a Swing JPopupMenu, not an AWT PopupMenu: native AWT tray menus ignore Windows display scaling
 * (tiny text at 150-225%), while Swing scales with the JDK's HiDPI support and uses the Windows look and feel.
 */
final class DesktopTray implements AutoCloseable {
 private final Path home,root;
 private final boolean offline;
 private final Runnable exit;
 private final TrayIcon icon;
 private final JMenuItem status=new JMenuItem("Initializing model...");
 private final JMenuItem pair=new JMenuItem("Connect account...");
 private final JMenuItem scan=new JMenuItem("Scan knowledge now");
 private final JCheckBoxMenuItem writes;
 private final JPopupMenu menu=new JPopupMenu();
 // Invisible owner window: lets the popup take focus and close when the user clicks elsewhere.
 private final JDialog invoker=new JDialog((Frame)null);
 private final javax.swing.Timer timer;
 private volatile Knowledge knowledge;
 private volatile Relay relay;
 private volatile boolean closed;
 private boolean allowWrites;
 private String shown="";

 static DesktopTray open(Path home,Path root,java.util.List<String> flags,Runnable exit)throws Exception{
  if(GraphicsEnvironment.isHeadless()||!SystemTray.isSupported())throw new IllegalStateException("Windows system tray is unavailable; use --serve for headless operation");
  AtomicReference<DesktopTray> result=new AtomicReference<>();
  AtomicReference<Exception> failure=new AtomicReference<>();
  EventQueue.invokeAndWait(()->{try{result.set(new DesktopTray(home,root,flags,exit));}catch(Exception e){failure.set(e);}});
  if(failure.get()!=null)throw failure.get();
  return result.get();
 }
 private DesktopTray(Path home,Path root,java.util.List<String> flags,Runnable exit)throws Exception{
  this.home=home;this.root=root;this.exit=exit;offline=flags.contains("--offline");
  Files.createDirectories(root);
  Path settings=home.resolve("desktop.json");
  if(Files.isRegularFile(settings))try{allowWrites=Main.JSON.readTree(Files.readString(settings)).path("allowRemoteWrites").asBoolean(false);}catch(Exception ignored){}
  if(flags.contains("--allow-remote-writes"))allowWrites=true;
  try{UIManager.setLookAndFeel(UIManager.getSystemLookAndFeelClassName());}catch(Exception ignored){}
  writes=new JCheckBoxMenuItem("Allow remote edits",allowWrites);
  writes.setEnabled(!offline);
  status.setEnabled(false);menu.add(status);menu.addSeparator();
  menu.add(item("Open knowledge folder",()->openPath(root)));
  menu.add(item("Open account in browser",()->browse(Main.DEFAULT_GATEWAY+"/account")));
  pair.setEnabled(false);pair.addActionListener(e->pair());menu.add(pair);
  writes.addActionListener(e->changeWrites());menu.add(writes); // ActionListener: user clicks only, not programmatic setSelected
  scan.setEnabled(false);scan.addActionListener(e->{Knowledge k=knowledge;if(k!=null&&!closed)k.requestScan(true);});menu.add(scan);
  menu.add(item("Show status",this::showStatus));
  menu.add(item("Open log",()->openPath(home.resolve("agent.log"))));
  menu.addSeparator();menu.add(item("Exit",()->{status.setText("Stopping...");pair.setEnabled(false);scan.setEnabled(false);writes.setEnabled(false);exit.run();}));
  invoker.setUndecorated(true);invoker.setType(Window.Type.UTILITY);invoker.setAlwaysOnTop(true);invoker.setSize(1,1);
  if(invoker.getGraphicsConfiguration().getDevice().isWindowTranslucencySupported(GraphicsDevice.WindowTranslucency.TRANSLUCENT))invoker.setOpacity(0f);
  invoker.addWindowFocusListener(new java.awt.event.WindowAdapter(){@Override public void windowLostFocus(java.awt.event.WindowEvent e){menu.setVisible(false);}});
  menu.addPopupMenuListener(new javax.swing.event.PopupMenuListener(){
   public void popupMenuWillBecomeVisible(javax.swing.event.PopupMenuEvent e){}
   public void popupMenuWillBecomeInvisible(javax.swing.event.PopupMenuEvent e){invoker.setVisible(false);}
   public void popupMenuCanceled(javax.swing.event.PopupMenuEvent e){invoker.setVisible(false);}
  });
  icon=new TrayIcon(image(Color.ORANGE),"MegaSkill - starting");
  icon.setImageAutoSize(true);icon.addActionListener(e->showStatus());
  icon.addMouseListener(new java.awt.event.MouseAdapter(){@Override public void mouseReleased(java.awt.event.MouseEvent e){if(e.isPopupTrigger()||e.getButton()==java.awt.event.MouseEvent.BUTTON3)showMenu(e.getX(),e.getY());}});
  SystemTray.getSystemTray().add(icon);
  timer=new javax.swing.Timer(1500,e->refresh());timer.start();
 }
 private JMenuItem item(String title,Runnable action){JMenuItem i=new JMenuItem(title);i.addActionListener(e->action.run());return i;}
 /** x,y: screen point of the tray click. Opens above/left of it inside the work area (JPopupMenu alone may cover the taskbar). */
 private void showMenu(int x,int y){
  if(closed)return;
  GraphicsConfiguration gc=null;
  for(GraphicsDevice d:GraphicsEnvironment.getLocalGraphicsEnvironment().getScreenDevices())if(d.getDefaultConfiguration().getBounds().contains(x,y)){gc=d.getDefaultConfiguration();break;}
  if(gc==null)gc=invoker.getGraphicsConfiguration();
  Rectangle r=gc.getBounds();Insets in=Toolkit.getDefaultToolkit().getScreenInsets(gc);Dimension m=menu.getPreferredSize();
  int left=r.x+in.left,top=r.y+in.top,right=r.x+r.width-in.right,bottom=r.y+r.height-in.bottom;
  int px=Math.max(left,Math.min(x,right-m.width));
  int py=y-m.height>=top?y-m.height:y;py=Math.max(top,Math.min(py,bottom-m.height));
  invoker.setLocation(px,py);invoker.setVisible(true);invoker.toFront();invoker.requestFocus();
  menu.show(invoker,0,0);
 }
 static BufferedImage image(Color state){
  BufferedImage b=new BufferedImage(32,32,BufferedImage.TYPE_INT_ARGB);
  Graphics2D g=b.createGraphics();
  try{
   g.setRenderingHint(RenderingHints.KEY_ANTIALIASING,RenderingHints.VALUE_ANTIALIAS_ON);
   g.setColor(new Color(32,52,80));g.fillRoundRect(1,1,30,30,9,9);
   g.setColor(Color.WHITE);g.setStroke(new BasicStroke(2.6f,BasicStroke.CAP_ROUND,BasicStroke.JOIN_ROUND));
   g.drawPolyline(new int[]{6,6,13,20,20},new int[]{22,8,16,8,22},5);
   g.setColor(new Color(32,52,80));g.fillOval(20,20,12,12);g.setColor(state);g.fillOval(22,22,8,8);
  }finally{g.dispose();}
  return b;
 }
 void ready(Knowledge k){
  EventQueue.invokeLater(()->{
   if(closed)return;knowledge=k;scan.setEnabled(true);pair.setEnabled(!offline);
   if(!offline){
    if(Files.isRegularFile(home.resolve("pair.json")))connect();
    else {refresh();pair();}
   }
   refresh();
  });
 }
 private synchronized void connect(){
  if(closed||offline||knowledge==null)return;
  if(relay!=null){relay.close();relay=null;}
  try{
   JsonNode cfg=Main.JSON.readTree(Files.readString(home.resolve("pair.json")));
   relay=new Relay(knowledge,cfg,allowWrites);relay.start();
  }catch(Exception e){error("Could not connect. Please pair the account again.");}
 }
 private void pair(){
  if(closed||offline||knowledge==null)return;
  browse(Main.DEFAULT_GATEWAY+"/account");
  JPasswordField token=new JPasswordField(34);
  JPanel p=new JPanel(new BorderLayout(0,8));
  p.add(new JLabel("<html>Sign in in the browser, click <b>Create credential</b>,<br>then paste the credential here. Keep it private.</html>"),BorderLayout.NORTH);
  p.add(token,BorderLayout.CENTER);
  if(JOptionPane.showConfirmDialog(null,p,"Connect MegaSkill account",JOptionPane.OK_CANCEL_OPTION,JOptionPane.PLAIN_MESSAGE)!=JOptionPane.OK_OPTION){token.setText("");return;}
  char[] raw=token.getPassword();token.setText("");
  try{if(closed)return;Main.savePair(home,Main.DEFAULT_GATEWAY,new String(raw).trim());connect();refresh();}
  catch(Exception e){error("Invalid credential or unable to save settings. Try Connect account again.");}
  finally{java.util.Arrays.fill(raw,'\0');}
 }
 private void changeWrites(){
  if(closed)return;
  boolean requested=writes.isSelected();
  if(requested&&!allowWrites&&JOptionPane.showConfirmDialog(null,"Allow connected AI clients to create, edit and delete files inside the selected knowledge library?","Remote edits",JOptionPane.YES_NO_OPTION)!=JOptionPane.YES_OPTION){writes.setSelected(false);return;}
  try{Main.privateWrite(home.resolve("desktop.json"),Main.JSON.writeValueAsString(Map.of("allowRemoteWrites",requested)));allowWrites=requested;Relay active=relay;if(active!=null)active.setWritable(requested);}
  catch(Exception e){writes.setSelected(allowWrites);error("Could not save preference.");}
 }
 private String connection(){Relay active=relay;return offline?"Local only":active==null?"Not paired":active.state();}
 private JsonNode indexStatus(){Knowledge k=knowledge;return k==null?Main.JSON.createObjectNode():Main.JSON.valueToTree(Main.invoke(k,"get_status",Main.JSON.createObjectNode(),allowWrites));}
 private void refresh(){
  if(closed)return;
  JsonNode s=indexStatus();
  String conn=connection(),state=knowledge==null?"Initializing model":s.path("indexing").asBoolean()?"Indexing":s.path("errors").asInt()>0?"Index errors":"Ready";
  String value=state+" | "+conn;
  if(value.equals(shown))return;shown=value;status.setText(value);icon.setToolTip("MegaSkill - "+value);
  icon.setImage(image(s.path("errors").asInt()>0?new Color(239,92,85):state.equals("Ready")&&(conn.equals("Connected")||offline)?new Color(64,204,119):new Color(249,188,65)));
 }
 private void showStatus(){
  JsonNode s=indexStatus();
  JOptionPane.showMessageDialog(null,"Library: "+root+"\nGateway: "+connection()+"\nIndex: "+(knowledge==null?"Initializing":s.path("indexing").asBoolean()?"Scanning":"Idle")+"\nIndex errors: "+s.path("errors").asInt()+"\nRemote edits: "+(allowWrites&&!offline?"Enabled":"Disabled")+"\nLog: "+home.resolve("agent.log"),"MegaSkill",JOptionPane.INFORMATION_MESSAGE);
 }
 private void browse(String url){try{Desktop.getDesktop().browse(URI.create(url));}catch(Exception e){error("Open this URL in your browser: "+url);}}
 private void openPath(Path p){try{Desktop.getDesktop().open(p.toFile());}catch(Exception e){error("Cannot open "+p);}}
 private void error(String msg){JOptionPane.showMessageDialog(null,msg,"MegaSkill",JOptionPane.ERROR_MESSAGE);}
 @Override public synchronized void close(){
  if(closed)return;closed=true;
  if(relay!=null){relay.close();relay=null;}
  EventQueue.invokeLater(()->{timer.stop();menu.setVisible(false);invoker.dispose();SystemTray.getSystemTray().remove(icon);});
 }
}
