package com.rigour.shared.core.sync;

import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.security.*;
import java.util.*;
import javax.crypto.*;
import javax.crypto.spec.*;

/** Versioned AES-GCM envelope with a per-record data key. The caller supplies its own key domain and AAD. */
public final class RecordEnvelope {
    private RecordEnvelope(){}
    private static final SecureRandom RANDOM=new SecureRandom();
    private static SecretKey key(String encoded){
        byte[] key=Base64.getDecoder().decode(encoded);
        if(key.length!=32)throw new IllegalArgumentException();
        return new SecretKeySpec(key,"AES");
    }
    private static byte[] crypt(int mode,SecretKey key,byte[] iv,String context,byte[] value)throws GeneralSecurityException{
        var cipher=Cipher.getInstance("AES/GCM/NoPadding");
        cipher.init(mode,key,new GCMParameterSpec(128,iv));
        cipher.updateAAD(context.getBytes(StandardCharsets.UTF_8));
        return cipher.doFinal(value);
    }
    public static byte[] seal(String encoded,String context,byte[] value){
        try{
            var generator=KeyGenerator.getInstance("AES");
            generator.init(256);
            var data=generator.generateKey();
            byte[] first=new byte[12],second=new byte[12];
            RANDOM.nextBytes(first);RANDOM.nextBytes(second);
            var wrapped=crypt(Cipher.ENCRYPT_MODE,key(encoded),first,context,data.getEncoded());
            var body=crypt(Cipher.ENCRYPT_MODE,data,second,context,value);
            return ByteBuffer.allocate(72+body.length).put(first).put(second).put(wrapped).put(body).array();
        }catch(Exception unavailable){throw new IllegalStateException("KEY_UNAVAILABLE");}
    }
    public static byte[] open(String encoded,String context,byte[] bytes){
        try{
            var in=ByteBuffer.wrap(bytes);
            byte[] first=new byte[12],second=new byte[12],wrapped=new byte[48],body=new byte[bytes.length-72];
            in.get(first).get(second).get(wrapped).get(body);
            var data=new SecretKeySpec(crypt(Cipher.DECRYPT_MODE,key(encoded),first,context,wrapped),"AES");
            return crypt(Cipher.DECRYPT_MODE,data,second,context,body);
        }catch(Exception unavailable){throw new IllegalStateException("KEY_UNAVAILABLE");}
    }
}
