package top.kyarurat.signallab;

import java.util.List;

/** Legacy API 82 does not provide a supported module scope service. */
final class ScopeSource {
    static final boolean SUPPORTED=false;
    private ScopeSource() {}
    static android.content.SharedPreferences preferences(String group){return null;}
    static void delete(String group){throw new UnsupportedOperationException();}
    static void start(Runnable onChange) {}
    static List<String> read(){return null;}
}
