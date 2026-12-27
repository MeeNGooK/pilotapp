package com.meengook.sftpexplorer;
import android.app.*;
import android.os.*;
import android.content.*;
import android.database.Cursor;
import android.net.Uri;
import android.provider.OpenableColumns;
import android.text.InputType;
import android.view.*;
import android.widget.*;
import com.jcraft.jsch.*;
import java.io.*;
import java.util.*;
import java.util.concurrent.*;

public class MainActivity extends Activity {
    private final ExecutorService worker = Executors.newSingleThreadExecutor();
    private volatile boolean closing;
    private volatile Session session;
    private volatile ChannelSftp sftp;
    private LinearLayout root, login, controls;
    private EditText host, port, user, password;
    private TextView status, path;
    private ListView list;
    private Button connect, disconnect, up, refresh, upload, go;
    private String cwd = ".", pendingRemote;
    private boolean busy, connected;
    private final ArrayList<ChannelSftp.LsEntry> entries = new ArrayList<>();
    private final int SAVE=101, OPEN=102;

    @Override public void onCreate(Bundle state) {
        super.onCreate(state);
        root=new LinearLayout(this); root.setOrientation(LinearLayout.VERTICAL);
        int p=(int)(16*getResources().getDisplayMetrics().density);
        root.setPadding(p,p,p,p);
        if(Build.VERSION.SDK_INT>=30) root.setOnApplyWindowInsetsListener((v,i)->{
            android.graphics.Insets b=i.getInsets(WindowInsets.Type.systemBars());
            v.setPadding(p+b.left,p+b.top,p+b.right,p+b.bottom);return i;
        });
        TextView title=new TextView(this);title.setText("SFTP Explorer");title.setTextSize(24);root.addView(title);
        login=new LinearLayout(this);login.setOrientation(LinearLayout.VERTICAL);root.addView(login);
        host=field("Host / IP","",InputType.TYPE_CLASS_TEXT|InputType.TYPE_TEXT_VARIATION_URI);
        port=field("SSH port","22",InputType.TYPE_CLASS_NUMBER);
        user=field("Username","",InputType.TYPE_CLASS_TEXT);
        password=field("Password","",InputType.TYPE_CLASS_TEXT|InputType.TYPE_TEXT_VARIATION_PASSWORD);
        password.setSaveEnabled(false);
        LinearLayout row=new LinearLayout(this);root.addView(row);
        connect=button(row,"Connect",v->connect());disconnect=button(row,"Disconnect",v->disconnect());
        status=new TextView(this);status.setTextIsSelectable(true);status.setText("Disconnected");root.addView(status);
        path=new TextView(this);path.setTextIsSelectable(true);root.addView(path);
        controls=new LinearLayout(this);root.addView(controls);
        up=button(controls,"Up",v->navigate(".."));refresh=button(controls,"Refresh",v->navigate("."));
        go=button(controls,"Path",v->{EditText t=new EditText(this);t.setSingleLine(true);t.setText(cwd);
            new AlertDialog.Builder(this).setTitle("Remote directory").setView(t).setPositiveButton("Go",(d,k)->navigate(t.getText().toString())).setNegativeButton("Cancel",null).show();});
        upload=button(controls,"Upload",v->pickUpload());
        list=new ListView(this);root.addView(list,new LinearLayout.LayoutParams(-1,0,1));
        list.setOnItemClickListener((a,v,pos,id)->{
            if(busy||!connected||pos>=entries.size())return;
            ChannelSftp.LsEntry e=entries.get(pos);String n=e.getFilename();
            if(e.getAttrs().isDir())navigate(n);
            else if(e.getAttrs().isLink())new AlertDialog.Builder(this).setTitle(n).setItems(new String[]{"Open as directory","Download"},(d,k)->{if(k==0)navigate(n);else pickDownload(n);}).show();
            else pickDownload(n);
        });
        setContentView(root);updateControls();
    }
    private EditText field(String hint,String value,int type){
        EditText e=new EditText(this);e.setSingleLine(true);e.setHint(hint);e.setText(value);e.setInputType(type);login.addView(e);return e;
    }
    private Button button(LinearLayout row,String title,View.OnClickListener fn){
        Button b=new Button(this);b.setText(title);b.setAllCaps(false);b.setOnClickListener(fn);row.addView(b,new LinearLayout.LayoutParams(0,-2,1));return b;
    }
    private void updateControls(){
        login.setVisibility(connected?View.GONE:View.VISIBLE);
        connect.setEnabled(!busy&&!connected);disconnect.setEnabled(!busy&&connected);
        for(EditText e:new EditText[]{host,port,user,password})e.setEnabled(!busy&&!connected);
        for(Button b:new Button[]{up,refresh,go,upload})b.setEnabled(connected&&!busy);
        list.setEnabled(connected&&!busy);
    }
    private interface Job{void run()throws Exception;}
    private void runJob(String label,Job job){
        if(busy||closing)return;busy=true;status.setText(label);updateControls();
        worker.execute(()->{try{job.run();}catch(Exception e){
            if(session==null||!session.isConnected()||sftp==null||!sftp.isConnected()){
                closeConnection();runOnUiThread(()->{connected=false;entries.clear();list.setAdapter(null);path.setText("");});
            }
            String detail=e.getClass().getSimpleName()+": "+String.valueOf(e.getMessage());
            if(e instanceof SftpException)detail+=" (SFTP code "+((SftpException)e).id+")";
            final String msg=detail;runOnUiThread(()->status.setText(msg));
        }finally{runOnUiThread(()->{busy=false;if(!closing)updateControls();});}});
    }
    private void connect(){
        String h=host.getText().toString().trim(),u=user.getText().toString().trim(),pw=password.getText().toString();
        int p;try{p=Integer.parseInt(port.getText().toString().trim());if(p<1||p>65535)throw new Exception();}catch(Exception e){status.setText("Invalid port");return;}
        if(h.isEmpty()||u.isEmpty()){status.setText("Enter host and username");return;}
        password.setText("");
        ((android.view.inputmethod.InputMethodManager)getSystemService(INPUT_METHOD_SERVICE)).hideSoftInputFromWindow(root.getWindowToken(),0);
        runJob("Connecting...",()->{
            closeConnection();JSch j=new JSch();File known=new File(getFilesDir(),"known_hosts");if(!known.exists())known.createNewFile();j.setKnownHosts(known.getAbsolutePath());
            Session ss=j.getSession(u,h,p);session=ss;ss.setPassword(pw);
            ss.setConfig("StrictHostKeyChecking","ask");ss.setConfig("PreferredAuthentications","password");
            ss.setServerAliveInterval(15000);ss.setServerAliveCountMax(3);ss.setTimeout(30000);
            ss.setUserInfo(new UserInfo(){
                public String getPassphrase(){return null;}public String getPassword(){return pw;}
                public boolean promptPassword(String m){return true;}public boolean promptPassphrase(String m){return false;}
                public void showMessage(String m){runOnUiThread(()->status.setText(m));}
                public boolean promptYesNo(String m){
                    String l=m.toLowerCase(Locale.ROOT);
                    if(l.contains("changed")||l.contains("warning")||l.contains("offending"))return false;
                    CountDownLatch latch=new CountDownLatch(1);boolean[] yes={false};
                    runOnUiThread(()->{if(closing){latch.countDown();return;}
                        new AlertDialog.Builder(MainActivity.this).setTitle("Verify SSH host key")
                          .setMessage(m+"\n\nCompare the fingerprint with your server administrator before trusting.")
                          .setPositiveButton("Verified / Trust",(d,w)->{yes[0]=true;latch.countDown();})
                          .setNegativeButton("Reject",(d,w)->latch.countDown()).setOnCancelListener(d->latch.countDown()).show();
                    });
                    try{return latch.await(60,TimeUnit.SECONDS)&&yes[0];}catch(InterruptedException e){Thread.currentThread().interrupt();return false;}
                }
            });
            ss.connect(30000);ChannelSftp ch=(ChannelSftp)ss.openChannel("sftp");sftp=ch;ch.connect(30000);
            showDirectory();
        });
    }
    private void closeConnection(){if(sftp!=null){sftp.disconnect();sftp=null;}if(session!=null){session.disconnect();session=null;}}
    private void disconnect(){runJob("Disconnecting...",()->{closeConnection();runOnUiThread(()->{connected=false;entries.clear();list.setAdapter(null);path.setText("");status.setText("Disconnected");});});}
    private static String literal(String n){return n.replace("\\","\\\\").replace("*","\\*").replace("?","\\?");}
    private void navigate(String n){runJob("Loading...",()->{sftp.cd(literal(n));showDirectory();});}
    private void showDirectory()throws Exception{
        String dir=sftp.pwd();Vector<ChannelSftp.LsEntry> raw=sftp.ls(".");ArrayList<ChannelSftp.LsEntry> next=new ArrayList<>();
        for(ChannelSftp.LsEntry e:raw)if(!e.getFilename().equals(".")&&!e.getFilename().equals(".."))next.add(e);
        next.sort((a,b)->{int c=Boolean.compare(!a.getAttrs().isDir(),!b.getAttrs().isDir());return c!=0?c:a.getFilename().compareToIgnoreCase(b.getFilename());});
        ArrayList<String> labels=new ArrayList<>();
        for(ChannelSftp.LsEntry e:next)labels.add((e.getAttrs().isDir()?"[DIR] ":e.getAttrs().isLink()?"[LINK] ":"")+e.getFilename()+(e.getAttrs().isDir()?"":"   ("+e.getAttrs().getSize()+" B)"));
        runOnUiThread(()->{connected=true;cwd=dir;entries.clear();entries.addAll(next);path.setText(dir);list.setAdapter(new ArrayAdapter<>(this,android.R.layout.simple_list_item_1,labels));status.setText("Connected | "+next.size()+" entries");});
    }
    private void pickDownload(String name){
        pendingRemote=(cwd.endsWith("/")?cwd:cwd+"/")+name;
        Intent i=new Intent(Intent.ACTION_CREATE_DOCUMENT).setType("application/octet-stream").addCategory(Intent.CATEGORY_OPENABLE).putExtra(Intent.EXTRA_TITLE,name);startActivityForResult(i,SAVE);
    }
    private void pickUpload(){Intent i=new Intent(Intent.ACTION_OPEN_DOCUMENT).setType("*/*").addCategory(Intent.CATEGORY_OPENABLE);startActivityForResult(i,OPEN);}
    @Override protected void onActivityResult(int request,int result,Intent data){
        super.onActivityResult(request,result,data);if(result!=RESULT_OK||data==null||data.getData()==null||!connected)return;Uri uri=data.getData();
        if(request==SAVE&&pendingRemote!=null){String remote=pendingRemote;pendingRemote=null;
            runJob("Downloading...",()->{try(InputStream in=sftp.get(literal(remote));OutputStream out=getContentResolver().openOutputStream(uri,"w")){if(out==null)throw new IOException("Cannot open destination");copy(in,out);}runOnUiThread(()->status.setText("Download complete"));});
        }else if(request==OPEN){
            String name=null;try(Cursor c=getContentResolver().query(uri,new String[]{OpenableColumns.DISPLAY_NAME},null,null,null)){if(c!=null&&c.moveToFirst())name=c.getString(0);}
            if(name==null||name.isEmpty()||name.contains("/")||name.equals(".")||name.equals("..")){status.setText("Invalid file name");return;}final String dest=name;
            new AlertDialog.Builder(this).setTitle("Upload "+dest+"?").setMessage("Upload to "+cwd+". Existing files will not be overwritten.")
              .setPositiveButton("Upload",(d,w)->runJob("Uploading...",()->{
                try{sftp.lstat(literal(dest));throw new IOException("Remote file already exists");}
                catch(SftpException e){if(e.id!=ChannelSftp.SSH_FX_NO_SUCH_FILE)throw e;}
                try(InputStream in=getContentResolver().openInputStream(uri)){if(in==null)throw new IOException("Cannot open source");sftp.put(in,literal(dest));}showDirectory();
              })).setNegativeButton("Cancel",null).show();
        }
    }
    private static void copy(InputStream in,OutputStream out)throws IOException{byte[] b=new byte[65536];int n;while((n=in.read(b))!=-1)out.write(b,0,n);}
    @Override public void onDestroy(){closing=true;worker.execute(this::closeConnection);worker.shutdown();super.onDestroy();}
}
