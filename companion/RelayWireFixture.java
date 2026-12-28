// Independent JDK wire reference fixture; synthetic data only. JDK 17 source-file mode.
import java.io.*;
import java.nio.*;
import java.nio.file.*;
import java.security.*;
import java.util.*;
import java.util.zip.*;
import javax.crypto.*;
import javax.crypto.spec.*;

class RelayWireFixture {
    public static void main(String[] args) throws Exception {
        int version=Integer.parseInt(args[0]); if(version<1||version>2)throw new IllegalArgumentException();
        byte[] salt=new byte[16], nonce=new byte[8];
        SecureRandom random=new SecureRandom();random.nextBytes(salt);random.nextBytes(nonce);
        byte[] header=ByteBuffer.allocate(40).put(new byte[]{82,76,89,66,75,80}).put((byte)version)
            .put((byte)0).putInt(600000).putInt(262144).put(salt).put(nonce).array();
        PBEKeySpec spec=new PBEKeySpec("한국어-wire-fixture-😀".toCharArray(),salt,600000,256);
        byte[] key=SecretKeyFactory.getInstance("PBKDF2WithHmacSHA256").generateSecret(spec).getEncoded();
        spec.clearPassword();
        byte[] sample=new byte[300000];Arrays.fill(sample,(byte)'X');
        ByteArrayOutputStream payload=new ByteArrayOutputStream();
        DataOutputStream plain=new DataOutputStream(payload);
        plain.writeInt(1);plain.writeUTF("한글/fixture-😀.txt");plain.writeLong(sample.length);plain.write(sample);
        plain.write(MessageDigest.getInstance("SHA-256").digest(sample));plain.flush();
        byte[] all=payload.toByteArray();int seq=0,offset=0;
        try(DataOutputStream out=new DataOutputStream(Files.newOutputStream(Path.of(args[1]),StandardOpenOption.CREATE_NEW))){
            out.write(header);
            while(true){
                int n=Math.min(262144,all.length-offset);
                byte[] clear=Arrays.copyOfRange(all,offset,offset+n), stored=clear;
                if(version==2&&n>0){
                    Deflater d=new Deflater(Deflater.BEST_SPEED,true);
                    try{d.setInput(clear);d.finish();byte[] scratch=new byte[n];int l=d.deflate(scratch);
                        if(d.finished()&&l>0&&l<n)stored=Arrays.copyOf(scratch,l);
                    }finally{d.end();}
                }
                byte[] iv=ByteBuffer.allocate(12).put(nonce).putInt(seq).array();
                Cipher cipher=Cipher.getInstance("AES/GCM/NoPadding");
                cipher.init(Cipher.ENCRYPT_MODE,new SecretKeySpec(key,"AES"),new GCMParameterSpec(128,iv));
                cipher.updateAAD(header);
                ByteBuffer aad=ByteBuffer.allocate(version==1?8:12).putInt(seq++).putInt(n);
                if(version==2)aad.putInt(stored.length);
                cipher.updateAAD(aad.array());out.writeInt(n);if(version==2)out.writeInt(stored.length);
                out.write(cipher.doFinal(stored));if(n==0)break;offset+=n;
            }
        }finally{Arrays.fill(key,(byte)0);}
    }
}
