package win.megaskill;

import java.awt.*;
import java.awt.event.*;
import java.awt.image.BufferedImage;
import java.net.URI;
import java.nio.file.*;
import java.util.concurrent.atomic.AtomicReference;
import javax.swing.*;
import javax.swing.plaf.basic.BasicPopupMenuUI;
import com.fasterxml.jackson.databind.JsonNode;

/**
 * System tray; the same JVM owns the index, MCP and gateway connection.
 * Status is shown by the icon's dot colour and tooltip. The right-click menu is short (folder, window, exit);
 * everything else (status details, device credential, account page, log) lives in the MegaSkill window,
 * opened by a left click or from the menu.
 * The menu is a Swing JPopupMenu with custom-painted, left-aligned items: native AWT tray menus ignore Windows
 * display scaling (tiny text at 150-225%), and the Windows look and feel reserves an empty icon gutter.
 */
final class DesktopTray implements AutoCloseable {
 static final Color GREEN=new Color(64,204,119),AMBER=new Color(249,188,65),RED=new Color(239,92,85);
 private final Path home,root;
 private final boolean offline;
 private final Runnable exit;
 private final TrayIcon icon;
 private final JPopupMenu menu=new JPopupMenu();
 // Invisible owner window: lets the popup take focus and close when the user clicks elsewhere.
 private final JDialog invoker=new JDialog((Frame)null);
 private final javax.swing.Timer timer;
 private JFrame window;
 private JLabel modelValue,indexValue,accountValue,message;
 private JPasswordField credential;
 private boolean savedCredentialPlaceholder;
 private boolean settingCredential;
 static final String SAVED_CREDENTIAL_MASK="************";
 private JTextArea sourcePaths;
 private JCheckBox localModel;
 private JButton saveSources;
 private volatile Knowledge knowledge;
 private volatile Relay relay;
 private volatile boolean closed;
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
  try{UIManager.setLookAndFeel(UIManager.getSystemLookAndFeelClassName());}catch(Exception ignored){}
  menu.setUI(new BasicPopupMenuUI());menu.setBackground(Color.WHITE);
  menu.setBorder(BorderFactory.createCompoundBorder(BorderFactory.createLineBorder(new Color(0xCCCCCC)),BorderFactory.createEmptyBorder(4,0,4,0)));
  menu.add(new Item("Open knowledge folder",()->openPath(root)));
  menu.add(new Item("Open indexing errors",this::openIndexErrors));
  menu.add(new Item("Account and status...",this::showWindow));
  menu.add(new Line());
  menu.add(new Item("Exit",exit));
  invoker.setUndecorated(true);invoker.setType(Window.Type.UTILITY);invoker.setAlwaysOnTop(true);invoker.setSize(1,1);
  if(invoker.getGraphicsConfiguration().getDevice().isWindowTranslucencySupported(GraphicsDevice.WindowTranslucency.TRANSLUCENT))invoker.setOpacity(0f);
  invoker.addWindowFocusListener(new WindowAdapter(){@Override public void windowLostFocus(WindowEvent e){menu.setVisible(false);}});
  menu.addPopupMenuListener(new javax.swing.event.PopupMenuListener(){
   public void popupMenuWillBecomeVisible(javax.swing.event.PopupMenuEvent e){}
   public void popupMenuWillBecomeInvisible(javax.swing.event.PopupMenuEvent e){invoker.setVisible(false);}
   public void popupMenuCanceled(javax.swing.event.PopupMenuEvent e){invoker.setVisible(false);}
  });
  icon=new TrayIcon(image(AMBER),"MegaSkill - starting");
  icon.setImageAutoSize(true);
  icon.addMouseListener(new MouseAdapter(){@Override public void mouseReleased(MouseEvent e){
   if(e.isPopupTrigger()||e.getButton()==MouseEvent.BUTTON3)showMenu(e.getX(),e.getY());
   else if(e.getButton()==MouseEvent.BUTTON1)showWindow();
  }});
  SystemTray.getSystemTray().add(icon);
  timer=new javax.swing.Timer(1500,e->refresh());timer.start();
  // First run: the credential can be pasted while the model is still downloading; the relay starts once it is ready.
  if(!offline&&!Files.isRegularFile(home.resolve("pair.json")))EventQueue.invokeLater(()->{browse(Main.DEFAULT_GATEWAY+"/account");showWindow();});
 }

 /** Left-aligned menu item: no icon gutter, light highlight while armed, scales with the display. */
 private static final class Item extends JMenuItem {
  Item(String text,Runnable action){super(text);setOpaque(false);setBorderPainted(false);setFocusPainted(false);addActionListener(e->action.run());}
  private int pad(){return getFontMetrics(getFont()).getHeight()/2+4;}
  @Override public Dimension getPreferredSize(){FontMetrics fm=getFontMetrics(getFont());return new Dimension(fm.stringWidth(getText())+pad()*2+24,fm.getHeight()+pad());}
  @Override protected void paintComponent(Graphics g0){
   Graphics2D g=(Graphics2D)g0.create();
   try{
    g.setRenderingHint(RenderingHints.KEY_TEXT_ANTIALIASING,RenderingHints.VALUE_TEXT_ANTIALIAS_LCD_HRGB);
    if(getModel().isArmed()){g.setColor(new Color(0xE5F1FB));g.fillRect(2,0,getWidth()-4,getHeight());}
    g.setFont(getFont());FontMetrics fm=g.getFontMetrics();g.setColor(isEnabled()?Color.BLACK:Color.GRAY);
    g.drawString(getText(),pad(),(getHeight()-fm.getHeight())/2+fm.getAscent());
   }finally{g.dispose();}
  }
 }
 private static final class Line extends JComponent {
  @Override public Dimension getPreferredSize(){return new Dimension(1,9);}
  @Override protected void paintComponent(Graphics g){g.setColor(new Color(0xD7D7D7));g.fillRect(6,getHeight()/2,getWidth()-12,1);}
 }

 /** x,y: screen point of the tray click. Opens above/left of it inside the work area (JPopupMenu alone may cover the taskbar). */
 static Point resolveClick(Point pointer,int eventX,int eventY,Rectangle bounds,double scaleX,double scaleY){
  if(pointer!=null)return pointer;
  // OpenJDK TrayIcon MouseEvent reports raw physical device pixels on HiDPI Windows, while AWT window bounds use logical coordinates.
  if(!bounds.contains(eventX,eventY)&&(scaleX>1.0||scaleY>1.0)){
   return new Point(bounds.x+(int)Math.round((eventX-bounds.x)/scaleX),bounds.y+(int)Math.round((eventY-bounds.y)/scaleY));
  }
  return new Point(eventX,eventY);
 }
 static Point menuLocation(int x,int y,Rectangle bounds,Insets insets,Dimension menuSize){
  int left=bounds.x+insets.left,top=bounds.y+insets.top;
  int right=bounds.x+bounds.width-insets.right,bottom=bounds.y+bounds.height-insets.bottom;
  int px=Math.max(left,Math.min(x,right-menuSize.width));
  int py=y-menuSize.height>=top?y-menuSize.height:y;
  py=Math.max(top,Math.min(py,bottom-menuSize.height));
  return new Point(px,py);
 }
 private void showMenu(int eventX,int eventY){
  if(closed)return;
  PointerInfo pi=MouseInfo.getPointerInfo();
  Point pointer=pi==null?null:pi.getLocation();
  GraphicsConfiguration gc=pi!=null&&pi.getDevice()!=null?pi.getDevice().getDefaultConfiguration():null;
  if(gc==null){
   int lx=pointer!=null?pointer.x:eventX,ly=pointer!=null?pointer.y:eventY;
   for(GraphicsDevice d:GraphicsEnvironment.getLocalGraphicsEnvironment().getScreenDevices())if(d.getDefaultConfiguration().getBounds().contains(lx,ly)){gc=d.getDefaultConfiguration();break;}
  }
  if(gc==null)gc=invoker.getGraphicsConfiguration();
  Rectangle r=gc.getBounds();var tx=gc.getDefaultTransform();
  Point click=resolveClick(pointer,eventX,eventY,r,tx.getScaleX(),tx.getScaleY());
  Point pos=menuLocation(click.x,click.y,r,Toolkit.getDefaultToolkit().getScreenInsets(gc),menu.getPreferredSize());
  invoker.setLocation(pos.x,pos.y);invoker.setVisible(true);invoker.toFront();invoker.requestFocus();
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
   if(closed)return;knowledge=k;
   if(sourcePaths!=null)loadSources();
   if(!offline&&Files.isRegularFile(home.resolve("pair.json")))connect();
   refresh();
  });
 }
 private synchronized void connect(){
  if(closed||offline||knowledge==null)return;
  if(relay!=null){relay.close();relay=null;}
  try{
   JsonNode cfg=Main.JSON.readTree(Files.readString(home.resolve("pair.json")));
   relay=new Relay(knowledge,cfg,true);relay.start(); // remote edits are always enabled (owner decision, 11 Dec 2026)
  }catch(Exception e){showMessage("Could not read the saved credential. Paste a new one.",true);}
 }

 // ---- MegaSkill window -------------------------------------------------------------------------------
 private void showWindow(){
  if(closed)return;
  if(window==null)buildWindow();
  refresh();
  window.setVisible(true);window.setState(Frame.NORMAL);window.toFront();window.requestFocus();
  if(!offline&&relay==null)credential.requestFocusInWindow();
 }
 private void buildWindow(){
  window=new JFrame("MegaSkill");window.setIconImage(image(GREEN));window.setDefaultCloseOperation(WindowConstants.HIDE_ON_CLOSE);
  JPanel p=new JPanel(new GridBagLayout());p.setBorder(BorderFactory.createEmptyBorder(14,18,14,18));
  GridBagConstraints c=new GridBagConstraints();c.anchor=GridBagConstraints.WEST;c.fill=GridBagConstraints.HORIZONTAL;c.insets=new Insets(3,0,3,12);
  modelValue=new JLabel(" ");indexValue=new JLabel(" ");accountValue=new JLabel(" ");
  int row=0;
  row=field(p,c,row,"Model",modelValue);
  row=field(p,c,row,"Library",new JLabel(root.toString()));
  row=field(p,c,row,"Index",indexValue);
  row=field(p,c,row,"Account",accountValue);
  c.gridx=0;c.gridwidth=2;c.weightx=1;
  c.gridy=row++;c.insets=new Insets(10,0,8,0);p.add(new JSeparator(),c);
  c.insets=new Insets(3,0,3,0);
  c.gridy=row++;p.add(new JLabel("<html>Sign in on the account page, click <b>Create credential</b>, paste it here and press Connect.<br>It is saved in the MegaSkill settings on this computer. Keep it private.</html>"),c);
  credential=new JPasswordField(38);
  credential.getDocument().addDocumentListener(new javax.swing.event.DocumentListener(){
   private void changed(){if(!settingCredential)savedCredentialPlaceholder=false;}
   public void insertUpdate(javax.swing.event.DocumentEvent e){changed();}
   public void removeUpdate(javax.swing.event.DocumentEvent e){changed();}
   public void changedUpdate(javax.swing.event.DocumentEvent e){changed();}
  });
  credential.addFocusListener(new FocusAdapter(){@Override public void focusGained(FocusEvent e){if(savedCredentialPlaceholder)credential.selectAll();}});
  showSavedCredential();
  JButton connect=new JButton("Connect");
  connect.addActionListener(e->connectFromWindow());credential.addActionListener(e->connectFromWindow());
  JPanel line=new JPanel(new BorderLayout(8,0));line.add(credential,BorderLayout.CENTER);line.add(connect,BorderLayout.EAST);
  c.gridy=row++;p.add(line,c);
  message=new JLabel(" ");c.gridy=row++;p.add(message,c);
  JPanel buttons=new JPanel(new FlowLayout(FlowLayout.LEFT,0,0));
  buttons.add(button("Open account page",()->browse(Main.DEFAULT_GATEWAY+"/account")));buttons.add(Box.createHorizontalStrut(8));
  buttons.add(button("Open knowledge folder",()->openPath(root)));buttons.add(Box.createHorizontalStrut(8));
  buttons.add(button("Open log",()->openPath(home.resolve("agent.log"))));buttons.add(Box.createHorizontalStrut(8));
  buttons.add(button("Indexing errors",this::openIndexErrors));buttons.add(Box.createHorizontalStrut(8));
  buttons.add(button("Diagnostics",()->openPath(home.resolve("diagnostics"))));
  c.gridy=row++;c.insets=new Insets(10,0,0,0);p.add(buttons,c);
  c.gridy=row++;p.add(new JSeparator(),c);
  c.gridy=row++;p.add(new JLabel("Folders to index (one absolute path per line; local read-only access)"),c);
  sourcePaths=new JTextArea(5,42);sourcePaths.setLineWrap(false);c.gridy=row++;p.add(new JScrollPane(sourcePaths),c);
  localModel=new JCheckBox("Organize documents with local model (v2 cards)");c.gridy=row++;p.add(localModel,c);
  saveSources=new JButton("Save");saveSources.addActionListener(e->saveSources());c.gridy=row++;p.add(saveSources,c);
  loadSources();
  if(offline){credential.setEnabled(false);connect.setEnabled(false);}
  window.addWindowListener(new WindowAdapter(){@Override public void windowClosing(WindowEvent e){showSavedCredential();message.setText(" ");}});
  window.setContentPane(p);window.pack();window.setMinimumSize(window.getSize());window.setLocationRelativeTo(null);
 }
 private void loadSources(){
  Knowledge k=knowledge;boolean ready=k!=null;sourcePaths.setEnabled(ready);localModel.setEnabled(ready);saveSources.setEnabled(ready);
  if(ready){var cfg=k.folders.get();sourcePaths.setText(cfg.paths());localModel.setSelected(cfg.localModel());}
 }
 private void saveSources(){
  Knowledge k=knowledge;if(k==null)return;String paths=sourcePaths.getText();boolean model=localModel.isSelected();saveSources.setEnabled(false);
  new SwingWorker<Void,Void>(){protected Void doInBackground()throws Exception{k.saveSettings(paths,model);return null;}protected void done(){saveSources.setEnabled(true);try{get();loadSources();showMessage("Settings saved.",false);}catch(Exception e){showMessage("Could not save settings: "+(e.getCause()==null?e.getMessage():e.getCause().getMessage()),true);}}}.execute();
 }
 private static int field(JPanel p,GridBagConstraints c,int row,String name,JComponent value){
  c.gridy=row;c.gridwidth=1;c.gridx=0;c.weightx=0;JLabel l=new JLabel(name);l.setForeground(Color.GRAY);p.add(l,c);
  c.gridx=1;c.weightx=1;p.add(value,c);return row+1;
 }
 private static JButton button(String text,Runnable action){JButton b=new JButton(text);b.addActionListener(e->action.run());return b;}
 private void showSavedCredential(){
  if(credential==null)return;
  // Display a fixed placeholder, never the actual persisted token (nor its length).
  boolean saved=Files.isRegularFile(home.resolve("pair.json"));
  settingCredential=true;
  try{credential.setText(saved?SAVED_CREDENTIAL_MASK:"");savedCredentialPlaceholder=saved;credential.setToolTipText(saved?"Credential saved. Select all and paste to replace.":"Paste device credential");}
  finally{settingCredential=false;}
 }
 static boolean reuseSavedCredential(boolean placeholder,char[] raw){return placeholder&&java.util.Arrays.equals(raw,SAVED_CREDENTIAL_MASK.toCharArray());}
 private void connectFromWindow(){
  char[] raw=credential.getPassword();
  try{
   if(closed||offline)return;
   if(!reuseSavedCredential(savedCredentialPlaceholder,raw))Main.savePair(home,Main.DEFAULT_GATEWAY,new String(raw).trim());
   showSavedCredential();
   if(knowledge!=null){connect();showMessage("Credential saved. Connecting...",false);}
   else showMessage("Credential saved. MegaSkill connects as soon as the model has loaded.",false);
   refresh();
  }catch(IllegalArgumentException e){showMessage("This is not a valid credential. Copy it again from the account page.",true);}
  catch(Exception e){showMessage("Could not save the credential ("+e.getClass().getSimpleName()+").",true);}
  finally{java.util.Arrays.fill(raw,'\0');showSavedCredential();}
 }
 private void showMessage(String text,boolean problem){
  if(window==null){if(problem)JOptionPane.showMessageDialog(null,text,"MegaSkill",JOptionPane.ERROR_MESSAGE);return;}
  message.setForeground(problem?new Color(0xB00020):new Color(0x1E7B3A));message.setText(text);
 }

 // ---- status ------------------------------------------------------------------------------------------
 private String connection(){Relay active=relay;return offline?"Local only":active==null?"Not connected":active.state();}
 private JsonNode indexStatus(){Knowledge k=knowledge;return k==null?Main.JSON.createObjectNode():Main.JSON.valueToTree(Main.invoke(k,"get_status",Main.JSON.createObjectNode(),true));}
 static String indexState(JsonNode status){return status.path("indexing").asBoolean()?"Indexing":"Ready";}
 static String indexSummary(JsonNode status){return status.path("indexed_files").asInt()+" files, "+(status.path("indexing").asBoolean()?"indexing...":status.path("watching").asBoolean()?"watching for changes":"idle");}
 private void refresh(){
  if(closed)return;
  JsonNode s=indexStatus();
  String conn=connection();
  String state=knowledge==null?Embedder.progress():indexState(s);
  String value=state+" | "+conn;
  if(!value.equals(shown)){
   shown=value;icon.setToolTip("MegaSkill - "+value);
   icon.setImage(image(conn.startsWith("Credential refused")?RED:state.equals("Ready")&&(conn.equals("Connected")||offline)?GREEN:AMBER));
  }
  if(window==null)return;
  modelValue.setText(knowledge==null?Embedder.progress():"Ready (multilingual-e5-small, on this computer)");
  if(knowledge!=null&&localModel!=null)localModel.setToolTipText(knowledge.analysis.status());
  indexValue.setText(knowledge==null?"Waiting for the model":indexSummary(s));
  accountValue.setText(switch(conn){
   case "Local only"->"Local only (started with --offline)";
   case "Not connected"->"Not connected: paste a device credential below";
   case "Credential refused - pair again"->"Credential refused: create a new one and paste it below";
   default->conn;
  });
  accountValue.setForeground(conn.equals("Connected")?new Color(0x1E7B3A):conn.startsWith("Credential refused")?new Color(0xB00020):Color.BLACK);
  if(window.getPreferredSize().width>window.getWidth())window.pack();
 }
 private void browse(String url){try{Desktop.getDesktop().browse(URI.create(url));}catch(Exception e){showMessage("Open this address in your browser: "+url,true);}}
 private void openIndexErrors(){
  Path report=home.resolve("index-errors.log");
  if(!Files.isRegularFile(report)){showMessage("Indexing error log is not available yet. It is created during indexing.",true);return;}
  try{if(System.getProperty("os.name").toLowerCase(java.util.Locale.ROOT).contains("win"))new ProcessBuilder("notepad.exe",report.toString()).start();else Desktop.getDesktop().open(report.toFile());}
  catch(Exception e){showMessage("Cannot open "+report,true);}
 }
 private void openPath(Path p){try{Desktop.getDesktop().open(p.toFile());}catch(Exception e){showMessage("Cannot open "+p,true);}}
 @Override public synchronized void close(){
  if(closed)return;closed=true;
  if(relay!=null){relay.close();relay=null;}
  EventQueue.invokeLater(()->{timer.stop();menu.setVisible(false);invoker.dispose();if(window!=null)window.dispose();SystemTray.getSystemTray().remove(icon);});
 }
}
