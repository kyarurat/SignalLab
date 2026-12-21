package top.kyarurat.signallab;

import android.content.Context;
import android.content.SharedPreferences;
import android.security.keystore.KeyGenParameterSpec;
import android.security.keystore.KeyPermanentlyInvalidatedException;
import android.security.keystore.KeyProperties;
import android.util.Base64;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.security.KeyStore;
import java.security.UnrecoverableKeyException;
import java.util.Arrays;
import javax.crypto.Cipher;
import javax.crypto.KeyGenerator;
import javax.crypto.SecretKey;
import javax.crypto.spec.GCMParameterSpec;

/** Local settings only. The panel, snapshots, and sync responses never need this credential. */
final class AmapSettings {
    private static final String STORE="AndroidKeyStore", ALIAS="top.kyarurat.signallab.amap.v1";
    private static final String CIPHER="AES/GCM/NoPadding", DATA="encrypted";
    private static final String LOCATION="enabled", MAP="mapEnabled";
    private static final int IV_BYTES=12, TAG_BITS=128, KEY_CHARS=32;
    private AmapSettings() {}

    private static SharedPreferences prefs(Context c) {
        return c.getSharedPreferences("amap_private",Context.MODE_PRIVATE);
    }

    private static KeyStore store() throws Exception {
        KeyStore keys=KeyStore.getInstance(STORE);
        keys.load(null);
        return keys;
    }

    private static SecretKey generate() throws GeneralSecurityException {
        KeyGenerator generator=KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES,STORE);
        generator.init(new KeyGenParameterSpec.Builder(ALIAS,
                KeyProperties.PURPOSE_ENCRYPT|KeyProperties.PURPOSE_DECRYPT)
                .setKeySize(256).setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE).build());
        return generator.generateKey();
    }

    private static String encrypt(String value) throws Exception {
        Cipher cipher=Cipher.getInstance(CIPHER);
        try {
            SecretKey key=(SecretKey)store().getKey(ALIAS,null);
            cipher.init(Cipher.ENCRYPT_MODE,key==null?generate():key);
        } catch(KeyPermanentlyInvalidatedException|UnrecoverableKeyException lost) {
            // Only an explicit replacement may create a new wrapping key.
            cipher.init(Cipher.ENCRYPT_MODE,generate());
        }
        byte[] iv=cipher.getIV();
        if(iv==null || iv.length!=IV_BYTES)throw new GeneralSecurityException();
        byte[] plain=value.getBytes(StandardCharsets.US_ASCII);
        try {
            byte[] encrypted=cipher.doFinal(plain);
            byte[] record=Arrays.copyOf(iv,iv.length+encrypted.length);
            System.arraycopy(encrypted,0,record,iv.length,encrypted.length);
            return Base64.encodeToString(record,Base64.NO_WRAP);
        } finally { Arrays.fill(plain,(byte)0); }
    }

    private static void disableBoth(Context c) {
        try { prefs(c).edit().putBoolean(LOCATION,false).putBoolean(MAP,false).apply(); }
        catch(RuntimeException ignored) {}
    }

    private static byte[] read(Context c,String requiredFlag) {
        try {
            SharedPreferences p=prefs(c);
            if(requiredFlag!=null && !p.getBoolean(requiredFlag,false))return null;
            String data=p.getString(DATA,null);
            if(data==null){
                if(p.getBoolean(LOCATION,false)||p.getBoolean(MAP,false))disableBoth(c);
                return null;
            }
            byte[] record=Base64.decode(data,Base64.NO_WRAP);
            if(record.length!=IV_BYTES+KEY_CHARS+TAG_BITS/8)throw new GeneralSecurityException();
            SecretKey key=(SecretKey)store().getKey(ALIAS,null);
            if(key==null)throw new GeneralSecurityException();
            Cipher cipher=Cipher.getInstance(CIPHER);
            cipher.init(Cipher.DECRYPT_MODE,key,new GCMParameterSpec(TAG_BITS,record,0,IV_BYTES));
            return cipher.doFinal(record,IV_BYTES,record.length-IV_BYTES);
        } catch(Exception unavailable) {
            // Preserve the ciphertext on a temporary Keystore failure, but stop using it.
            disableBoth(c);
            return null;
        }
    }

    private static boolean readable(Context c,String requiredFlag) {
        byte[] plain=read(c,requiredFlag);
        if(plain==null)return false;
        Arrays.fill(plain,(byte)0);
        return true;
    }

    static synchronized boolean hasKey(Context c) { return readable(c,null); }
    static synchronized boolean enabled(Context c) { return readable(c,LOCATION); }
    static synchronized boolean mapEnabled(Context c) { return readable(c,MAP); }
    static synchronized String keyIfEnabled(Context c) { return keyFor(c,LOCATION); }
    static synchronized String keyIfMapEnabled(Context c) { return keyFor(c,MAP); }

    private static String keyFor(Context c,String requiredFlag) {
        byte[] plain=read(c,requiredFlag);
        if(plain==null)return null;
        try { return new String(plain,StandardCharsets.US_ASCII); }
        finally { Arrays.fill(plain,(byte)0); }
    }

    static synchronized void save(Context c,String newKeyOrEmpty,boolean enable,boolean mapEnable) throws Exception {
        String value=newKeyOrEmpty==null?"":newKeyOrEmpty.trim();
        try {
            SharedPreferences.Editor edit=prefs(c).edit();
            if(!value.isEmpty()){
                // The SDK authenticates the actual credential and its package/signature binding.
                if(!value.matches("[0-9A-Za-z]{32}"))throw new IllegalArgumentException("Key 格式不正确");
                edit.putString(DATA,encrypt(value));
            } else if((enable||mapEnable) && !hasKey(c))throw new IllegalArgumentException("请重新填写 Key");
            if(!edit.putBoolean(LOCATION,enable).putBoolean(MAP,mapEnable).commit())
                throw new IOException("无法保存高德设置");
        } catch(Exception failure) {
            disableBoth(c);
            throw failure;
        }
    }

    static synchronized void clear(Context c) throws Exception {
        try {
            if(!prefs(c).edit().clear().commit())throw new IOException("无法清除高德设置");
        } finally {
            KeyStore keys=store();
            if(keys.containsAlias(ALIAS))keys.deleteEntry(ALIAS);
        }
    }
}
