package dev.lowlatency.remote;

import android.Manifest;
import android.app.*;
import android.content.*;
import android.content.pm.PackageManager;
import android.graphics.Typeface;
import android.media.projection.MediaProjectionManager;
import android.net.Uri;
import android.os.*;
import android.provider.Settings;
import android.view.*;
import android.widget.*;
import com.topjohnwu.superuser.Shell;
import java.time.Instant;
import java.time.ZoneId;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicBoolean;
import org.json.JSONObject;

public class MainActivity extends Activity {
    private final ExecutorService io=Executors.newSingleThreadExecutor();
    private final Handler main=new Handler(Looper.getMainLooper());
    private LinearLayout body,panel,logPage;
    private ScrollView scroll;
    private TextView status,code,expiry,message,webAddress,stopHint,systemStatus,rootStatus,logText;
    private EditText endpoint,caller;
    private Button toggle,serviceButton,renew,rootButton;
    private boolean advanced,resumed,loadingCode,renewManually,leaving,showingLog,pickerOpen,pickerLostFocus,systemPageOpen;
    private static final AtomicBoolean checkingRoot=new AtomicBoolean();
    private long expiresAt,retryAfter;
    private int codeEpoch;
    private String digits="",cachedOrigin;
    private final Runnable poll=new Runnable(){public void run(){if(resumed&&!showingLog){render();main.postDelayed(this,1000);}}};

    private int dp(int value){return Math.round(value*getResources().getDisplayMetrics().density);}
    private TextView label(LinearLayout parent,String s,int sp){
        TextView t=new TextView(this);t.setText(s);t.setTextSize(sp);parent.addView(t);return t;
    }
    private Button button(LinearLayout parent,String s,Runnable click){
        Button b=new Button(this);b.setText(s);b.setFilterTouchesWhenObscured(true);parent.addView(b);
        b.setOnClickListener(v->{try{
            if(checkingRoot.get()){message.setText("请等待 Root 检查结束");return;}
            click.run();
        }catch(RuntimeException e){showError(e);}});return b;
    }
    private EditText field(LinearLayout parent,String hint,String initial){
        EditText e=new EditText(this);e.setSingleLine();e.setHint(hint);e.setText(initial);e.setSaveEnabled(false);parent.addView(e);return e;
    }
    private String currentOrigin(){
        if(cachedOrigin==null)try{cachedOrigin=Enrollment.origin(this);}catch(Exception unavailable){cachedOrigin="";}
        return cachedOrigin;
    }
    private void showError(Exception e){message.setText(e.getMessage()==null?"操作暂不可用":e.getMessage());}
    private interface Operation {void run() throws Exception;}
    private void background(Operation operation,Runnable success){
        io.submit(()->{try{operation.run();runOnUiThread(()->{if(resumed)success.run();});}
            catch(Exception e){runOnUiThread(()->{if(resumed)showError(e);});}});
    }
    private void setAdvanced(boolean value){
        OwnerScreen.setEditing(this,value||showingLog);
        advanced=value;panel.setVisibility(value?View.VISIBLE:View.GONE);toggle.setText(value?"收起高级设置":"高级设置");
        if(value)updateSettings();
        if(!value)message.setText("");
        render();
    }
    private void showLog(boolean open){
        OwnerScreen.setEditing(this,open||advanced);
        showingLog=open;
        body.setVisibility(open?View.GONE:View.VISIBLE);
        logPage.setVisibility(open?View.VISIBLE:View.GONE);
        main.removeCallbacks(poll);
        if(open)refreshLog();else{render();if(resumed)main.post(poll);}
        scroll.scrollTo(0,0);
    }
    private void refreshLog(){
        String events=EventLog.history(this);
        logText.setText(events.isEmpty()?"暂无记录":events);
    }
    private void openSystem(Intent intent,int request){
        OwnerScreen.setExternalPrompt(this,true);
        systemPageOpen=true;
        try{startActivityForResult(intent,request);}
        catch(RuntimeException unavailable){
            systemPageOpen=false;
            OwnerScreen.setExternalPrompt(this,false);
            message.setText("本机未提供该系统页面，可从系统设置打开本应用详情");
        }
    }
    private void openBatterySettings(){
        boolean exempt=getSystemService(PowerManager.class).isIgnoringBatteryOptimizations(getPackageName());
        Intent settings=exempt?new Intent(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS):
            new Intent(Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS,Uri.fromParts("package",getPackageName(),null));
        // Some MIUI versions route the implicit action to a different vendor power policy.
        Intent androidSettings=new Intent(settings).setPackage("com.android.settings");
        openSystem(androidSettings.resolveActivity(getPackageManager())!=null?androidSettings:settings,6);
    }
    private void updateSettings(){
        boolean notifications=getSystemService(NotificationManager.class).areNotificationsEnabled();
        boolean restricted=getSystemService(ActivityManager.class).isBackgroundRestricted();
        boolean exempt=getSystemService(PowerManager.class).isIgnoringBatteryOptimizations(getPackageName());
        systemStatus.setText("应用通知"+(notifications?"已开启":"已关闭")+"  ·  后台运行"+(restricted?"受系统限制":"未受系统限制")+
            "\n电池优化"+(exempt?"已豁免":"未豁免"));
        String last=EventLog.lastRootCheck(this);
        rootStatus.setText(last.isEmpty()?"尚未在本机检查 Root":"上次检查  "+last);
        rootButton.setEnabled(!checkingRoot.get());
    }
    private void checkRoot(){
        if(!resumed||!advanced||checkingRoot.get())return;
        OwnerScreen.setExternalPrompt(this,true);
        checkingRoot.set(true);
        rootButton.setEnabled(false);rootStatus.setText("正在检查，请在本机处理可能出现的 Root 授权提示");
        Context app=getApplicationContext();
        io.execute(()->{
            boolean granted=false;
            try(Shell check=Shell.Builder.create().setContext(app).setTimeout(45).build()){
                granted=check.isRoot();
            }catch(Exception unavailable){granted=false;}
            try{EventLog.record(app,granted?EventLog.Event.ROOT_OK:EventLog.Event.ROOT_UNAVAILABLE);}
            finally{
                main.post(()->{
                    checkingRoot.set(false);
                    OwnerScreen.setExternalPrompt(app,false);
                    if(!isDestroyed())updateSettings();
                });
            }
        });
    }
    private void forgetCode(){
        digits="";expiresAt=0;retryAfter=0;codeEpoch++;loadingCode=false;renewManually=false;
        if(code!=null){code.setText("—");expiry.setText("");}
    }
    private void requestCode(boolean force){
        if(!resumed||leaving||advanced||showingLog||loadingCode||!AgentService.allowed(this))return;
        boolean online=AgentService.status(this).optBoolean("coordinatorConnected");
        if(!online)return;
        if(!force&&SystemClock.elapsedRealtime()<retryAfter)return;
        if(force){forgetCode();}loadingCode=true;int epoch=codeEpoch;
        io.submit(()->{
            try{
                JSONObject reply=Enrollment.devicePost(this,"/api/device/pairing");
                String value=reply.getString("code");
                if(!value.matches("[0-9]{8}"))throw new IllegalStateException("协调服务返回了无效配对码");
                long end=Instant.parse(reply.getString("expiresAt")).toEpochMilli();
                if(end<=System.currentTimeMillis())throw new IllegalStateException("配对码已过期，请检查手机与服务器时钟");
                runOnUiThread(()->{if(epoch!=codeEpoch)return;loadingCode=false;digits=value;expiresAt=end;message.setText("");render();});
            }catch(Exception e){runOnUiThread(()->{if(epoch!=codeEpoch)return;loadingCode=false;digits="";retryAfter=SystemClock.elapsedRealtime()+8000;showError(e);});}
        });
    }
    private void render(){
        if(status==null||showingLog)return;
        JSONObject s=AgentService.status(this);
        boolean enabled=s.optBoolean("enabled"),online=s.optBoolean("coordinatorConnected");
        boolean running=s.optBoolean("running"),active=s.optBoolean("sessionActive");
        String state=enabled?(running?"已请求启用 · 服务运行中":"已请求启用 · 等待服务启动"):(running?"已请求停止 · 正在退出":"服务已停止");
        state+="\n协调服务"+(online?"已连接":"未连接")+"  ·  "+(active?"控制会话进行中":"当前无控制会话");
        if(enabled&&!online&&!s.optString("lastError","").isEmpty())state+="\n"+s.optString("lastError");
        String origin=currentOrigin();
        webAddress.setText(origin.isEmpty()?"请先在高级设置中填写服务地址":"在控制端浏览器打开此地址并输入配对码\n"+origin);
        status.setText(state);serviceButton.setText(enabled?"停止远控":"启用远控");
        boolean boot=AgentService.autoStartOnBoot(this);
        stopHint.setText(boot?"停止会断开当前会话。下次开机将自动启用。":"停止会断开当前会话。下次开机保持停止。");
        if(advanced&&rootButton.isEnabled()==checkingRoot.get())updateSettings();
        renew.setVisibility(enabled&&online&&!advanced?View.VISIBLE:View.GONE);
        if(!enabled||!online||advanced){code.setText("—");expiry.setText(advanced?"高级设置期间暂停远程控制":!enabled?"启用后显示一次性配对码":"设备上线后自动显示");return;}
        if(!digits.isEmpty()&&System.currentTimeMillis()>=expiresAt){forgetCode();renewManually=true;}
        renew.setText(renewManually?"重新获取配对码":"更换配对码");
        if(renewManually){code.setText("—");expiry.setText("配对码已到期");return;}
        if(digits.isEmpty()){
            code.setText("—");expiry.setText("正在获取配对码…");
            requestCode(false);
        }else{
            code.setText(digits);
            long seconds=Math.max(0,(expiresAt-System.currentTimeMillis()+999)/1000);
            expiry.setText(String.format(java.util.Locale.ROOT,"%d:%02d 后到期",seconds/60,seconds%60));
        }
    }
    private void enable(){
        if(currentOrigin().isEmpty()){setAdvanced(true);message.setText("填写一次 HTTPS 服务地址即可启用");if(endpoint!=null)endpoint.requestFocus();return;}
        if(Build.VERSION.SDK_INT>=33&&checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS)!=PackageManager.PERMISSION_GRANTED){
            OwnerScreen.permission(true);
            requestPermissions(new String[]{Manifest.permission.POST_NOTIFICATIONS},5);return;
        }
        try{AgentService.enable(this);message.setText("");render();}catch(RuntimeException e){showError(e);}
    }
    private void buildAdvanced(){
        panel=new LinearLayout(this);panel.setOrientation(LinearLayout.VERTICAL);body.addView(panel);
        String origin=currentOrigin();String configured="";
        try{configured=Enrollment.preset(this);}catch(Exception ignored){}
        if(configured.isEmpty()&&!Store.prefs(this).contains("sealed")){
            endpoint=field(panel,"HTTPS 服务根地址",origin);
            button(panel,"保存地址并启用",()->{
                final String address=endpoint.getText().toString();
                background(()->Enrollment.setOrigin(this,address),()->{cachedOrigin=null;setAdvanced(false);enable();});
            });
        }else{
            label(panel,"协调服务",14);label(panel,origin,16);
        }
        CheckBox boot=new CheckBox(this);boot.setText("开机时自动启用远控");panel.addView(boot);
        boot.setFilterTouchesWhenObscured(true);
        boot.setChecked(AgentService.autoStartOnBoot(this));
        boot.setOnCheckedChangeListener((v,on)->{
            AgentService.setAutoStartOnBoot(this,on);
            render();
        });
        label(panel,"首次配置时，请在本机检查 Root 并按需允许系统授权。以后可直接从已配对的浏览器连接。",14);
        rootButton=button(panel,"检查或授权 Root",this::checkRoot);
        rootStatus=label(panel,"",14);
        systemStatus=label(panel,"",14);
        if("Xiaomi".equalsIgnoreCase(Build.MANUFACTURER)||"Redmi".equalsIgnoreCase(Build.BRAND))
            label(panel,"MIUI 的“自启动”权限可在下方“本应用系统设置”中查看。应用内的开机选项可单独设置。",14);
        button(panel,"应用通知设置",()->openSystem(new Intent(Settings.ACTION_APP_NOTIFICATION_SETTINGS)
            .putExtra(Settings.EXTRA_APP_PACKAGE,getPackageName()),6));
        label(panel,"需要其他应用从后台冷启动远控时，可申请本应用的电池优化豁免。系统会请你确认；已豁免时可在系统列表恢复优化。",14);
        button(panel,"电池优化设置",this::openBatterySettings);
        button(panel,"本应用系统设置",()->openSystem(new Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS,
            Uri.fromParts("package",getPackageName(),null)),6));
        button(panel,"选择允许收发的目录",()->openSystem(new Intent(Intent.ACTION_OPEN_DOCUMENT_TREE)
            .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION|Intent.FLAG_GRANT_WRITE_URI_PERMISSION|Intent.FLAG_GRANT_PERSISTABLE_URI_PERMISSION),2));
        button(panel,"授权本次系统录屏备用方式",()->openSystem(getSystemService(MediaProjectionManager.class).createScreenCaptureIntent(),3));
        button(panel,"打开输入法设置",()->openSystem(new Intent(Settings.ACTION_INPUT_METHOD_SETTINGS),6));
        button(panel,"选择文字输入法",()->{
            OwnerScreen.setExternalPrompt(this,true);pickerOpen=true;pickerLostFocus=false;
            try{getSystemService(android.view.inputmethod.InputMethodManager.class).showInputMethodPicker();}
            catch(RuntimeException unavailable){pickerOpen=false;OwnerScreen.setExternalPrompt(this,false);throw unavailable;}
        });
        CheckBox diagnostics=new CheckBox(this);diagnostics.setText("记录不含地址的连接与唤醒诊断");panel.addView(diagnostics);
        diagnostics.setChecked(Store.prefs(this).getBoolean("iceDiagnostics",IceDiagnostics.localTest(this)));
        diagnostics.setOnCheckedChangeListener((v,on)->Store.prefs(this).edit().putBoolean("iceDiagnostics",on).apply());
        caller=field(panel,"外部调用方包名","dev.lowlatency.sample");
        button(panel,"授权此外部应用",()->{
            String pkg=caller.getText().toString().trim();
            try{String fp=Store.fingerprint(this,pkg);new AlertDialog.Builder(this).setTitle("允许启动、停止及查询服务？")
                .setMessage(pkg+"\nSHA-256\n"+fp).setNegativeButton("取消",null)
                .setPositiveButton("授权",(d,w)->{Store.prefs(this).edit().putString("caller."+pkg,fp).apply();EventLog.record(this,EventLog.Event.CALLER_GRANTED);}).show();}
            catch(Exception e){message.setText("未找到已安装应用或签名不兼容");}
        });
        button(panel,"撤销此外部应用",()->{
            String key="caller."+caller.getText().toString().trim();
            if(Store.prefs(this).contains(key)){
                Store.prefs(this).edit().remove(key).apply();EventLog.record(this,EventLog.Event.CALLER_REVOKED);
                message.setText("已撤销外部调用授权");
            }else message.setText("该应用没有本机授权");
        });
        button(panel,"撤销所有浏览器配对",()->new AlertDialog.Builder(this).setMessage("所有已配对浏览器都将失去控制权。")
            .setNegativeButton("取消",null).setPositiveButton("撤销",(d,w)->{
                AgentService.disable(this);forgetCode();
                background(()->{Enrollment.devicePost(this,"/api/device/revoke");EventLog.record(this,EventLog.Event.BROWSERS_REVOKED);},
                    ()->message.setText("配对已撤销，服务已停止"));}).show());
        button(panel,"打开本机测试画面",()->{
            OwnerScreen.setEditing(this,false);
            advanced=false;leaving=true;panel.setVisibility(View.GONE);toggle.setText("高级设置");
            // Keep the original code valid. The next screen is a test target, not a new pairing card.
            startActivity(new Intent(this,TestActivity.class));
        });
    }
    @Override protected void onCreate(Bundle saved){
        super.onCreate(saved);getWindow().addFlags(WindowManager.LayoutParams.FLAG_SECURE);setTitle("手机远控");
        scroll=new ScrollView(this);
        LinearLayout pages=new LinearLayout(this);pages.setOrientation(LinearLayout.VERTICAL);
        pages.setPadding(dp(18),dp(18),dp(18),dp(20));scroll.addView(pages);setContentView(scroll);
        body=new LinearLayout(this);body.setOrientation(LinearLayout.VERTICAL);pages.addView(body);
        status=label(body,"",16);webAddress=label(body,"",16);label(body,"网页配对码",19);
        code=label(body,"—",46);code.setTypeface(Typeface.MONOSPACE,Typeface.BOLD);code.setGravity(Gravity.CENTER);
        code.setSaveEnabled(false);code.setTextIsSelectable(false);
        expiry=label(body,"",14);expiry.setGravity(Gravity.CENTER);
        renew=button(body,"更换配对码",()->requestCode(true));message=label(body,"",14);
        serviceButton=button(body,"启用远控",()->{if(AgentService.allowed(this)){AgentService.disable(this);forgetCode();render();}else enable();});
        stopHint=label(body,"",14);
        button(body,"查看事件日志",()->showLog(true));
        toggle=button(body,"高级设置",()->setAdvanced(!advanced));buildAdvanced();
        logPage=new LinearLayout(this);logPage.setOrientation(LinearLayout.VERTICAL);pages.addView(logPage);
        button(logPage,"返回",()->showLog(false));label(logPage,"本机事件日志",22);
        label(logPage,"手机时区 "+ZoneId.systemDefault().getId()+" · 最近 "+EventLog.LIMIT+" 条，最新在前",14);
        button(logPage,"刷新日志",this::refreshLog);logText=label(logPage,"",15);logText.setSaveEnabled(false);
        if(saved!=null){advanced=saved.getBoolean("settings");showingLog=saved.getBoolean("log");
            pickerOpen=saved.getBoolean("picker");pickerLostFocus=pickerOpen;systemPageOpen=saved.getBoolean("systemPage");}
        panel.setVisibility(advanced?View.VISIBLE:View.GONE);toggle.setText(advanced?"收起高级设置":"高级设置");
        body.setVisibility(showingLog?View.GONE:View.VISIBLE);logPage.setVisibility(showingLog?View.VISIBLE:View.GONE);
        if(showingLog)refreshLog();else render();
    }
    void hideForPairedSession(){
        if(advanced||showingLog||isFinishing())return;
        leaving=true;forgetCode();message.setText("");
        if(!moveTaskToBack(true))finish();
    }
    boolean isLeaving(){return leaving;}
    @Override protected void onStart(){super.onStart();leaving=false;cachedOrigin=null;OwnerScreen.enter(this);OwnerScreen.setEditing(this,advanced||showingLog);}
    @Override protected void onResume(){super.onResume();resumed=true;if(advanced)updateSettings();main.post(poll);}
    @Override protected void onPostResume(){
        super.onPostResume();
        String error=AgentService.restore(this,true);
        if(error!=null)message.setText(error);
    }
    @Override protected void onPause(){resumed=false;main.removeCallbacks(poll);super.onPause();}
    @Override protected void onStop(){forgetCode();OwnerScreen.left(this,isChangingConfigurations());super.onStop();}
    @Override protected void onDestroy(){io.shutdown();super.onDestroy();}
    @Override protected void onSaveInstanceState(Bundle state){
        super.onSaveInstanceState(state);state.putBoolean("settings",advanced);state.putBoolean("log",showingLog);
        state.putBoolean("picker",pickerOpen);state.putBoolean("systemPage",systemPageOpen);
    }
    @Override public void onBackPressed(){if(showingLog)showLog(false);else if(advanced)setAdvanced(false);else super.onBackPressed();}
    @Override public void onWindowFocusChanged(boolean focused){
        super.onWindowFocusChanged(focused);
        if(pickerOpen&&!focused)pickerLostFocus=true;
        if(pickerOpen&&focused&&pickerLostFocus)pickerOpen=false;
        if(focused&&resumed&&!pickerOpen&&!systemPageOpen&&!checkingRoot.get())
            OwnerScreen.setExternalPrompt(this,false);
    }
    @Override public void onRequestPermissionsResult(int code,String[] p,int[] r){
        super.onRequestPermissionsResult(code,p,r);
        if(code==5){OwnerScreen.permission(false);if(r.length>0&&r[0]==PackageManager.PERMISSION_GRANTED)enable();else message.setText("启用远控需要允许常驻通知");}
    }
    @Override protected void onActivityResult(int request,int result,Intent data){
        super.onActivityResult(request,result,data);
        if(request==2||request==3||request==6){systemPageOpen=false;OwnerScreen.setExternalPrompt(this,false);}
        if(result!=RESULT_OK||data==null)return;
        if(request==3){AgentService.projection=data;message.setText("本次录屏许可已准备");return;}
        if(request!=2||data.getData()==null)return;
        Uri tree=data.getData();
        try{
            int flags=data.getFlags()&(Intent.FLAG_GRANT_READ_URI_PERMISSION|Intent.FLAG_GRANT_WRITE_URI_PERMISSION);
            getContentResolver().takePersistableUriPermission(tree,flags);
            String old=Store.prefs(this).getString("tree","");
            Store.prefs(this).edit().putString("tree",tree.toString()).apply();
            EventLog.record(this,EventLog.Event.SHARED_FOLDER_SET);
            if(!old.isEmpty()&&!old.equals(tree.toString()))try{getContentResolver().releasePersistableUriPermission(Uri.parse(old),3);}catch(Exception ignored){}
            message.setText("共享目录已更新");
        }catch(Exception e){message.setText("目录授权失败");}
    }
}
