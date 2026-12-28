package top.kyarurat.signallab;

import java.nio.ByteBuffer;
import java.nio.charset.CharacterCodingException;
import java.nio.charset.StandardCharsets;
import java.util.Base64;

/** One UTF-8 limit for the local bridge and unpadded Base64URL shell requests. */
final class PanelRequest {
    static final int MAX_BYTES=16*1024;
    private static final int MAX_ENCODED=(MAX_BYTES*4+2)/3;

    static boolean valid(String body){
        return body!=null && body.length()<=MAX_BYTES &&
                body.getBytes(StandardCharsets.UTF_8).length<=MAX_BYTES;
    }
    static String decode(String body,boolean shell)throws CharacterCodingException{
        if(!shell){
            if(!valid(body))throw new IllegalArgumentException("size");
            return body;
        }
        if(body==null || body.length()>MAX_ENCODED)throw new IllegalArgumentException("size");
        byte[] bytes=Base64.getUrlDecoder().decode(body);
        if(bytes.length>MAX_BYTES)throw new IllegalArgumentException("size");
        return StandardCharsets.UTF_8.newDecoder().decode(ByteBuffer.wrap(bytes)).toString();
    }
}
