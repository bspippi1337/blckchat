package com.blckswan.blckchat;

import android.content.Context;
import android.content.SharedPreferences;
import android.os.Build;
import android.security.keystore.KeyGenParameterSpec;
import android.security.keystore.KeyProperties;
import android.util.Base64;

import java.security.KeyFactory;
import java.security.KeyPair;
import java.security.KeyPairGenerator;
import java.security.KeyStore;
import java.security.PrivateKey;
import java.security.PublicKey;
import java.security.SecureRandom;
import java.security.interfaces.ECPublicKey;
import java.security.spec.ECGenParameterSpec;
import java.security.spec.PKCS8EncodedKeySpec;
import java.security.spec.X509EncodedKeySpec;
import java.util.Arrays;

import javax.crypto.Cipher;
import javax.crypto.KeyAgreement;
import javax.crypto.KeyGenerator;
import javax.crypto.SecretKey;
import javax.crypto.spec.GCMParameterSpec;

/**
 * Two explicit Android identities for an experimental *static* ECDH SMS chat.
 *
 * API 31+: native non-exportable AndroidKeyStore P-256 ECDH private key.
 * API 26-30: software-generated P-256 ECDH private key wrapped at rest
 * using a separate non-exportable AndroidKeyStore AES-256-GCM key.
 * On API 26-30 the private key exists in process memory during agreement;
 * this is NOT equivalent to hardware-backed ECDH and cannot guarantee
 * hardware isolation, forward secrecy or resistance to a compromised OS.
 *
 * No plaintext private-key material is written to disk or exposed to
 * backups. Missing/corrupted wrapping keys fail closed.
 */
public final class SmsIdentityStore {
    private static final String NATIVE_ALIAS="blckchat42_sms_ecdh_p256_v1";
    private static final String WRAP_ALIAS="blckchat42_legacy_ecdh_wrap_v1";
    private static final String PREFS="blckchat42_legacy_identity_v1";
    private static final String PUB="public_x509";
    private static final String SEALED="sealed_private_pkcs8";
    private static final String NONCE="aes_gcm_nonce";
    private static final byte[] AAD=
        "BLCKCHAT42-ANDROID-LEGACY-IDENTITY-V1".getBytes(java.nio.charset.StandardCharsets.US_ASCII);

    private final Context app;
    private final ECPublicKey publicKey;

    public SmsIdentityStore(Context context) throws Exception {
        app=context.getApplicationContext();
        if(Build.VERSION.SDK_INT>=31) {
            publicKey=loadNativeIdentity();
        }else {
            publicKey=loadWrappedIdentity();
        }
    }

    public boolean isHardwareEcdhMode() {
        return Build.VERSION.SDK_INT>=31;
    }

    public ECPublicKey publicKey() {
        return publicKey;
    }

    private static String b64(byte[] raw) {
        return Base64.encodeToString(raw,
            Base64.URL_SAFE|Base64.NO_PADDING|Base64.NO_WRAP);
    }
    private static byte[] unb64(String text) {
        if(text==null||text.isEmpty()||text.length()>1024||
           !text.matches("[A-Za-z0-9_-]+"))
            throw new SecurityException("Ugyldig lagret identitet");
        return Base64.decode(text,
            Base64.URL_SAFE|Base64.NO_PADDING|Base64.NO_WRAP);
    }

    private static KeyStore keyStore() throws Exception {
        KeyStore ks=KeyStore.getInstance("AndroidKeyStore");
        ks.load(null);
        return ks;
    }

    private static ECPublicKey loadNativeIdentity() throws Exception {
        KeyStore ks=keyStore();
        if(!ks.containsAlias(NATIVE_ALIAS)) {
            KeyPairGenerator gen=KeyPairGenerator.getInstance("EC","AndroidKeyStore");
            gen.initialize(new KeyGenParameterSpec.Builder(NATIVE_ALIAS,
                KeyProperties.PURPOSE_AGREE_KEY)
                .setAlgorithmParameterSpec(new ECGenParameterSpec("secp256r1"))
                .setUserAuthenticationRequired(false).build());
            gen.generateKeyPair();
            ks=keyStore();
        }
        java.security.cert.Certificate cert=ks.getCertificate(NATIVE_ALIAS);
        if(cert==null||!(cert.getPublicKey() instanceof ECPublicKey))
            throw new SecurityException("Android Keystore mangler ECDH-identiteten");
        return (ECPublicKey)cert.getPublicKey();
    }

    private static SecretKey createWrapKey() throws Exception {
        KeyGenerator gen=KeyGenerator.getInstance(
            KeyProperties.KEY_ALGORITHM_AES,"AndroidKeyStore");
        gen.init(new KeyGenParameterSpec.Builder(WRAP_ALIAS,
            KeyProperties.PURPOSE_ENCRYPT|KeyProperties.PURPOSE_DECRYPT)
            .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
            .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
            .setKeySize(256)
            .setRandomizedEncryptionRequired(true)
            .setUserAuthenticationRequired(false)
            .build());
        return gen.generateKey();
    }

    private ECPublicKey loadWrappedIdentity() throws Exception {
        SharedPreferences prefs=app.getSharedPreferences(PREFS,Context.MODE_PRIVATE);
        boolean any=prefs.contains(PUB)||prefs.contains(SEALED)||prefs.contains(NONCE);
        KeyStore ks=keyStore();

        if(any) {
            // A partial write, missing hardware key, or restored preferences
            // must never be mistaken for a valid, newly generated identity.
            if(!(prefs.contains(PUB)&&prefs.contains(SEALED)&&prefs.contains(NONCE))
               ||!ks.containsAlias(WRAP_ALIAS))
                throw new SecurityException(
                    "Gammel nøkkel kan ikke gjenopprettes. Slett appdata og par på nytt.");
            ECPublicKey pub=parsePublic(unb64(prefs.getString(PUB,null)));
            byte[] pkcs8=unwrap(prefs,(SecretKey)ks.getKey(WRAP_ALIAS,null));
            try {
                PrivateKey privateKey=KeyFactory.getInstance("EC").generatePrivate(
                    new PKCS8EncodedKeySpec(pkcs8));
                checkPair(privateKey,pub);
            }finally {
                Arrays.fill(pkcs8,(byte)0);
            }
            return pub;
        }

        // Key exists but credentials are missing: e.g. preferences were reset.
        // Deleting that orphaned WRAP key is safe; it does not expose a
        // previously used identity. Never reuse it for a different pair.
        if(ks.containsAlias(WRAP_ALIAS)) {
            ks.deleteEntry(WRAP_ALIAS);
        }
        SecretKey wrapping=createWrapKey();
        KeyPairGenerator generator=KeyPairGenerator.getInstance("EC");
        generator.initialize(new ECGenParameterSpec("secp256r1"),new SecureRandom());
        KeyPair identity=generator.generateKeyPair();
        byte[] encoded=identity.getPrivate().getEncoded();
        if(encoded==null||encoded.length<60)
            throw new SecurityException("Kan ikke kryptere den private EC-nøkkelen");
        try {
            Cipher cipher=Cipher.getInstance("AES/GCM/NoPadding");
            cipher.init(Cipher.ENCRYPT_MODE,wrapping);
            cipher.updateAAD(AAD);
            byte[] iv=cipher.getIV();
            if(iv==null||iv.length!=12)
                throw new SecurityException("Ugyldig AES-GCM nonce");
            byte[] ciphertext=cipher.doFinal(encoded);
            if(!prefs.edit()
                .putString(PUB,b64(identity.getPublic().getEncoded()))
                .putString(SEALED,b64(ciphertext))
                .putString(NONCE,b64(iv))
                .commit())
                throw new SecurityException("Kunne ikke lagre kryptert privat nøkkel");
        }finally {
            Arrays.fill(encoded,(byte)0);
        }
        return (ECPublicKey)identity.getPublic();
    }

    private static ECPublicKey parsePublic(byte[] x509) throws Exception {
        if(x509.length<80||x509.length>120)
            throw new SecurityException("Ugyldig offentlig EC-nøkkel");
        PublicKey key=KeyFactory.getInstance("EC").generatePublic(
            new X509EncodedKeySpec(x509));
        if(!(key instanceof ECPublicKey))
            throw new SecurityException("Ugyldig offentlig EC-nøkkel");
        return (ECPublicKey)key;
    }

    private byte[] unwrap(SharedPreferences prefs,SecretKey secret) throws Exception {
        if(secret==null)throw new SecurityException("Krypteringsnøkkelen mangler");
        byte[] nonce=unb64(prefs.getString(NONCE,null));
        byte[] sealed=unb64(prefs.getString(SEALED,null));
        if(nonce.length!=12||sealed.length<32||sealed.length>512)
            throw new SecurityException("Ugyldig kryptert nøkkelblob");
        Cipher cipher=Cipher.getInstance("AES/GCM/NoPadding");
        cipher.init(Cipher.DECRYPT_MODE,secret,new GCMParameterSpec(128,nonce));
        cipher.updateAAD(AAD);
        return cipher.doFinal(sealed);
    }

    private static void checkPair(PrivateKey privateKey,ECPublicKey pub)
        throws Exception {
        // Check both ECDH sides against an independent ephemeral key pair.
        // This catches restored/corrupted mismatched public-private pairs.
        KeyPairGenerator generator=KeyPairGenerator.getInstance("EC");
        generator.initialize(new ECGenParameterSpec("secp256r1"));
        KeyPair probe=generator.generateKeyPair();
        KeyAgreement left=KeyAgreement.getInstance("ECDH");
        left.init(privateKey);
        left.doPhase(probe.getPublic(),true);
        byte[] a=left.generateSecret();
        KeyAgreement right=KeyAgreement.getInstance("ECDH");
        right.init(probe.getPrivate());
        right.doPhase(pub,true);
        byte[] b=right.generateSecret();
        try {
            if(a.length!=32 || !java.security.MessageDigest.isEqual(a,b))
                throw new SecurityException("Gjenopprettet EC-nøkkelpar stemmer ikke");
        }finally {
            Arrays.fill(a,(byte)0);
            Arrays.fill(b,(byte)0);
        }
    }

    public byte[] agree(PublicKey peer) throws Exception {
        // Identity is read only from a keystore or its authenticated wrapping.
        PrivateKey privateKey;
        KeyAgreement agreement;
        if(isHardwareEcdhMode()) {
            privateKey=(PrivateKey)keyStore().getKey(NATIVE_ALIAS,null);
            agreement=KeyAgreement.getInstance("ECDH","AndroidKeyStore");
        }else {
            SharedPreferences prefs=app.getSharedPreferences(PREFS,Context.MODE_PRIVATE);
            SecretKey wrapping=(SecretKey)keyStore().getKey(WRAP_ALIAS,null);
            byte[] encoded=unwrap(prefs,wrapping);
            try {
                privateKey=KeyFactory.getInstance("EC").generatePrivate(
                    new PKCS8EncodedKeySpec(encoded));
            }finally {
                Arrays.fill(encoded,(byte)0);
            }
            agreement=KeyAgreement.getInstance("ECDH");
        }
        if(privateKey==null)
            throw new SecurityException("Privat nøkkel er utilgjengelig");
        agreement.init(privateKey);
        agreement.doPhase(peer,true);
        return agreement.generateSecret();
    }
}
