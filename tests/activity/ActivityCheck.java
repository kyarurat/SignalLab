import java.util.HashMap;
import java.util.function.Consumer;

class ActivityCheck {
    static class Intent {
        String getStringExtra(String key) { return "ticket".equals(key) ? "valid" : null; }
    }
    // METHOD readTicket

    class Handler {
        Runnable timer;
        void postDelayed(Runnable r,long delay) { assert delay>0; timer=r; }
        void removeCallbacks(Runnable r) { if(timer==r)timer=null; }
        void post(Runnable r) {
            // Force the earliest possible handoff before the worker continues.
            r.run();
            if(linkData!=null) linkData.published=true;
        }
    }
    final Handler main=new Handler();
    interface ViewParent {}
    static class ViewGroup implements ViewParent {
        void removeView(WebView view) { view.parent=null; }
    }
    static class WebView {
        ViewParent parent;
        boolean broken, destroyed;
        Consumer<String> callback;
        ViewParent getParent() { return parent; }
        void destroy() { assert parent==null && !destroyed; destroyed=true; }
        void evaluateJavascript(String script,Consumer<String> result) {
            if(broken)throw new IllegalStateException();
            callback=result;
        }
    }
    WebView panel=new WebView();
    Runnable backTimeout, wakePanel=()->{};
    boolean finished;
    boolean isFinishing() { return finished; }
    boolean isDestroyed() { return false; }
    void finish() { assert !finished; finished=true; }
    // METHOD handleBack
    // METHOD cancelBack
    // METHOD releasePanel

    static class JSONException extends Exception {}
    static class JSONObject {
        boolean published;
        final HashMap<String,Object> values=new HashMap<>();
        JSONObject put(String k,Object v) throws JSONException { values.put(k,v); return this; }
        JSONObject optJSONObject(String k) { return (JSONObject)values.get(k); }
        boolean optBoolean(String k) {
            assert !published : "SnapshotReader read after handoff";
            return Boolean.TRUE.equals(values.get(k));
        }
        String optString(String k,String fallback) { return (String)values.getOrDefault(k,fallback); }
        String getString(String k) { return (String)values.get(k); }
    }
    static class Network {}
    Network network=new Network();
    Network defaultNetwork() { return network; }
    Object getApplicationContext() { return this; }
    boolean active=true, checkingIp=true;
    JSONObject linkData,cellData;
    static class NetworkSnapshot {
        static JSONObject sample;
        static Runnable duringQuery;
        static JSONObject read(Object context) {
            if(sample==null)throw new IllegalStateException();
            return sample;
        }
        static void queryPublicIp(JSONObject request) throws JSONException {
            JSONObject n=request.optJSONObject("network");
            assert n.optBoolean("available");
            duringQuery.run();
            n.put("publicIpStatus","ok").put("publicIp","192.0.2.1");
        }
    }
    // METHOD collectNetwork

    static void checkPanel() {
        ActivityCheck a=new ActivityCheck();
        a.handleBack();
        a.panel.callback.accept("true");
        assert !a.finished && a.main.timer==null;
        a.handleBack();
        Consumer<String> stale=a.panel.callback;
        a.cancelBack();
        a.handleBack();
        stale.accept("false");
        assert !a.finished && a.main.timer!=null;
        a.main.timer.run();
        a.panel.callback.accept("false");
        assert a.finished;

        ActivityCheck b=new ActivityCheck();
        WebView detached=b.panel;
        b.handleBack();
        b.releasePanel();
        detached.callback.accept("false");
        assert detached.destroyed && b.panel==null && b.main.timer==null && !b.finished;
        b.handleBack();
        assert b.finished;

        ActivityCheck c=new ActivityCheck();
        WebView attached=c.panel;
        attached.parent=new ViewGroup();
        attached.broken=true;
        c.handleBack();
        assert c.finished && c.main.timer==null;
        c.releasePanel();
        assert attached.destroyed;
    }

    static void checkCapture() throws Exception {
        assert readTicket(null)==null;
        assert readTicket(new Intent(){
            String getStringExtra(String key) { throw new IllegalArgumentException("bad extra"); }
        })==null;
        assert "valid".equals(readTicket(new Intent()));

        ActivityCheck a=new ActivityCheck();
        a.collectNetwork(true);
        assert !a.checkingIp && a.linkData==null;
        NetworkSnapshot.sample=new JSONObject().put("cells",new JSONObject());
        a.checkingIp=true;
        a.collectNetwork(true);
        assert !a.checkingIp && a.linkData==null && a.cellData!=null;

        for(String expected:new String[]{"ok","changed","timeout","error","offline"}) {
            ActivityCheck capture=new ActivityCheck();
            NetworkSnapshot.sample=new JSONObject().put("network",new JSONObject().put("available",true));
            if(expected.equals("offline"))capture.network=null;
            NetworkSnapshot.duringQuery=()->{
                assert capture.linkData.published && capture.checkingIp;
                if(expected.equals("changed"))capture.network=new Network();
                if(expected.equals("timeout")){
                    capture.active=false;
                    capture.linkData.values.put("publicIpStatus","timeout");
                }
                if(expected.equals("error"))throw new IllegalStateException();
            };
            capture.collectNetwork(true);
            assert !capture.checkingIp && expected.equals(capture.linkData.getString("publicIpStatus")) : expected;
            assert expected.equals("ok") == (capture.linkData.getString("publicIp")!=null);
        }
    }

    public static void main(String[] args) throws Exception {
        checkPanel();
        checkCapture();
        System.out.println("PASS panel back/release, ticket parsing, snapshot handoff and IP completion");
    }
}
