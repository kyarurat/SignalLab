package top.kyarurat.signallab;

import java.security.GeneralSecurityException;
import java.security.InvalidKeyException;
import java.security.UnrecoverableKeyException;
import java.util.HashMap;
import java.util.Map;
import javax.crypto.SecretKey;

/** In-memory Android service doubles for the host test only. No device storage is accessed. */
final class Context {
    static final int MODE_PRIVATE=0;
    final SharedPreferences settings=new SharedPreferences();
    SharedPreferences getSharedPreferences(String name,int mode) {
        if(mode!=MODE_PRIVATE || !"amap_private".equals(name))throw new AssertionError("private preferences");
        return settings;
    }
}

final class SharedPreferences {
    final Map<String,Object> data=new HashMap<>();
    boolean failCommit;
    boolean getBoolean(String key,boolean fallback){return (Boolean)data.getOrDefault(key,fallback);}
    String getString(String key,String fallback){return (String)data.getOrDefault(key,fallback);}
    Editor edit(){return new Editor();}
    final class Editor {
        private final Map<String,Object> pending=new HashMap<>();
        private boolean clear;
        Editor putBoolean(String key,boolean value){pending.put(key,value);return this;}
        Editor putString(String key,String value){pending.put(key,value);return this;}
        Editor clear(){clear=true;return this;}
        void apply(){if(clear)data.clear();data.putAll(pending);}
        // A failed disk write can still leave the process's in-memory preferences updated.
        boolean commit(){apply();return !failCommit;}
    }
}

final class Base64 {
    static final int NO_WRAP=2;
    static String encodeToString(byte[] data,int flags){return java.util.Base64.getEncoder().encodeToString(data);}
    static byte[] decode(String data,int flags){return java.util.Base64.getDecoder().decode(data);}
}

final class KeyPermanentlyInvalidatedException extends InvalidKeyException {}
final class KeyProperties {
    static final int PURPOSE_ENCRYPT=1, PURPOSE_DECRYPT=2;
    static final String KEY_ALGORITHM_AES="AES", BLOCK_MODE_GCM="GCM", ENCRYPTION_PADDING_NONE="NoPadding";
}

final class KeyGenParameterSpec {
    static final class Builder {
        final String alias;
        final int purposes;
        int bits;
        String mode,padding;
        Builder(String alias,int purposes){this.alias=alias;this.purposes=purposes;}
        Builder setKeySize(int bits){this.bits=bits;return this;}
        Builder setBlockModes(String mode){this.mode=mode;return this;}
        Builder setEncryptionPaddings(String padding){this.padding=padding;return this;}
        Builder build(){return this;}
    }
}

final class KeyStore {
    static final Map<String,SecretKey> keys=new HashMap<>();
    static KeyStore getInstance(String name){
        if(!"AndroidKeyStore".equals(name))throw new AssertionError("Keystore provider");
        return new KeyStore();
    }
    void load(Object unused){}
    SecretKey getKey(String alias,char[] ignored) throws UnrecoverableKeyException {return keys.get(alias);}
    boolean containsAlias(String alias){return keys.containsKey(alias);}
    void deleteEntry(String alias){keys.remove(alias);}
}

final class KeyGenerator {
    private String alias;
    static KeyGenerator getInstance(String algorithm,String provider) {
        if(!"AES".equals(algorithm) || !"AndroidKeyStore".equals(provider))throw new AssertionError("AES provider");
        return new KeyGenerator();
    }
    void init(KeyGenParameterSpec.Builder spec){
        if(spec.bits!=256 || spec.purposes!=3 || !"GCM".equals(spec.mode) || !"NoPadding".equals(spec.padding))
            throw new AssertionError("key parameters");
        alias=spec.alias;
    }
    SecretKey generateKey() throws GeneralSecurityException {
        javax.crypto.KeyGenerator generator=javax.crypto.KeyGenerator.getInstance("AES");
        generator.init(256);
        SecretKey key=generator.generateKey();
        KeyStore.keys.put(alias,key);
        return key;
    }
}
