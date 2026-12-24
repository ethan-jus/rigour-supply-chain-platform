package com.rigour.integration.application.service.wecom;

import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.security.*;
import java.util.*;
import javax.crypto.*;
import javax.crypto.spec.*;
import org.springframework.core.env.Environment;
import org.springframework.stereotype.Component;
import tools.jackson.databind.ObjectMapper;

/** A fresh data key per event. The wrapping key is versioned and supplied by the platform environment. */
@Component
public class EventEnvelope {
    private final Environment env;
    private static final SecureRandom RANDOM=new SecureRandom();
    private static final ObjectMapper JSON=new ObjectMapper();
    public EventEnvelope(Environment env){this.env=env;}
    public record Content(String employeeId,String userid,String externalId){
        @Override public String toString(){return "[protected]";}
    }
    private SecretKey key(String version){
        byte[] key=Base64.getDecoder().decode(env.getRequiredProperty("WECOM_EVENT_KEK_"+version));
        if(key.length!=32)throw new IllegalArgumentException();
        return new SecretKeySpec(key,"AES");
    }
    private byte[] crypt(int mode,SecretKey key,byte[] iv,String context,byte[] value)throws GeneralSecurityException{
        var cipher=Cipher.getInstance("AES/GCM/NoPadding");
        cipher.init(mode,key,new GCMParameterSpec(128,iv));
        cipher.updateAAD(context.getBytes(StandardCharsets.UTF_8));
        return cipher.doFinal(value);
    }
    public byte[] seal(String version,String context,Content value){
        try{
            var generator=KeyGenerator.getInstance("AES");
            generator.init(256);
            var data=generator.generateKey();
            byte[] first=new byte[12],second=new byte[12];
            RANDOM.nextBytes(first);RANDOM.nextBytes(second);
            var wrapped=crypt(Cipher.ENCRYPT_MODE,key(version),first,context,data.getEncoded());
            var body=crypt(Cipher.ENCRYPT_MODE,data,second,context,JSON.writeValueAsBytes(value));
            return ByteBuffer.allocate(72+body.length).put(first).put(second).put(wrapped).put(body).array();
        }catch(Exception unavailable){throw new ScopeModels.Failure("KEY_UNAVAILABLE");}
    }
    public Content open(String version,String context,byte[] bytes){
        try{
            var in=ByteBuffer.wrap(bytes);
            byte[] first=new byte[12],second=new byte[12],wrapped=new byte[48],body=new byte[bytes.length-72];
            in.get(first).get(second).get(wrapped).get(body);
            var data=new SecretKeySpec(crypt(Cipher.DECRYPT_MODE,key(version),first,context,wrapped),"AES");
            return JSON.readValue(crypt(Cipher.DECRYPT_MODE,data,second,context,body),Content.class);
        }catch(Exception unavailable){throw new ScopeModels.Failure("KEY_UNAVAILABLE");}
    }
}
