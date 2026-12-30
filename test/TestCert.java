import java.io.ByteArrayInputStream;
import java.lang.reflect.Method;
import java.math.BigInteger;
import java.security.KeyFactory;
import java.security.KeyPair;
import java.security.KeyPairGenerator;
import java.security.PrivateKey;
import java.security.Signature;
import java.security.cert.CertificateFactory;
import java.security.cert.X509Certificate;
import java.security.interfaces.RSAPrivateKey;
import java.security.interfaces.RSAPublicKey;
import java.security.spec.RSAPublicKeySpec;

public class TestCert {
    public static void main(String[] args) throws Exception {
        KeyPairGenerator gen = KeyPairGenerator.getInstance("RSA");
        gen.initialize(2048);
        KeyPair kp = gen.generateKeyPair();
        PrivateKey priv = kp.getPrivate();

        Class<?> cls = Class.forName("com.nibajun.carlink.AdbTls");
        Method m = cls.getDeclaredMethod("buildSelfSignedCert", PrivateKey.class);
        m.setAccessible(true);
        byte[] der = (byte[]) m.invoke(null, priv);
        System.out.println("DER length = " + der.length);

        CertificateFactory cf = CertificateFactory.getInstance("X.509");
        X509Certificate cert = (X509Certificate) cf.generateCertificate(new ByteArrayInputStream(der));
        System.out.println("Subject = " + cert.getSubjectX500Principal());
        System.out.println("Issuer  = " + cert.getIssuerX500Principal());
        System.out.println("Valid   = " + cert.getNotBefore() + " ~ " + cert.getNotAfter());
        cert.checkValidity();
        cert.verify(cert.getPublicKey());

        RSAPublicKey pubInCert = (RSAPublicKey) cert.getPublicKey();
        RSAPublicKey pubFromPriv = (RSAPublicKey) KeyFactory.getInstance("RSA")
                .generatePublic(new RSAPublicKeySpec(((RSAPrivateKey) priv).getModulus(), BigInteger.valueOf(65537)));
        if (!pubInCert.getModulus().equals(pubFromPriv.getModulus())) throw new AssertionError("modulus mismatch");
        System.out.println("Cert public key matches private key: OK");
        System.out.println("SigAlg = " + cert.getSigAlgName() + ", version = " + cert.getVersion());
        System.out.println("TEST PASSED");
    }
}