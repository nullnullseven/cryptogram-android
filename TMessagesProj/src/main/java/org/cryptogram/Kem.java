package org.cryptogram;

import org.bouncycastle.crypto.SecretWithEncapsulation;
import org.bouncycastle.pqc.crypto.mlkem.MLKEMExtractor;
import org.bouncycastle.pqc.crypto.mlkem.MLKEMGenerator;
import org.bouncycastle.pqc.crypto.mlkem.MLKEMKeyGenerationParameters;
import org.bouncycastle.pqc.crypto.mlkem.MLKEMKeyPairGenerator;
import org.bouncycastle.pqc.crypto.mlkem.MLKEMParameters;
import org.bouncycastle.pqc.crypto.mlkem.MLKEMPrivateKeyParameters;
import org.bouncycastle.pqc.crypto.mlkem.MLKEMPublicKeyParameters;

import java.security.SecureRandom;

final class Kem {

    static final int PUBLIC = 1184, PRIVATE = 2400, SEALED = 1088, SECRET = 32;
    private static final MLKEMParameters TYPE = MLKEMParameters.ml_kem_768;

    private Kem() {}

    static byte[] generate(SecureRandom random) {
        MLKEMKeyPairGenerator generator = new MLKEMKeyPairGenerator();
        generator.init(new MLKEMKeyGenerationParameters(random, TYPE));
        return ((MLKEMPrivateKeyParameters) generator.generateKeyPair().getPrivate()).getEncoded();
    }

    static byte[] publicKey(byte[] privateKey) {
        return new MLKEMPrivateKeyParameters(TYPE, privateKey).getPublicKey();
    }

    static byte[][] seal(byte[] publicKey, SecureRandom random) {
        if (publicKey.length != PUBLIC) {
            throw new IllegalArgumentException("damaged");
        }
        SecretWithEncapsulation sealed = new MLKEMGenerator(random).generateEncapsulated(new MLKEMPublicKeyParameters(TYPE, publicKey));
        return new byte[][]{sealed.getEncapsulation(), sealed.getSecret()};
    }

    static byte[] open(byte[] privateKey, byte[] sealed) {
        if (privateKey.length != PRIVATE || sealed.length != SEALED) {
            throw new IllegalArgumentException("damaged");
        }
        return new MLKEMExtractor(new MLKEMPrivateKeyParameters(TYPE, privateKey)).extractSecret(sealed);
    }
}
