package org.cryptogram;

import org.signal.libsignal.protocol.IdentityKeyPair;
import org.signal.libsignal.protocol.SessionBuilder;
import org.signal.libsignal.protocol.SessionCipher;
import org.signal.libsignal.protocol.SignalProtocolAddress;
import org.signal.libsignal.protocol.ecc.ECKeyPair;
import org.signal.libsignal.protocol.kem.KEMKeyPair;
import org.signal.libsignal.protocol.kem.KEMKeyType;
import org.signal.libsignal.protocol.message.CiphertextMessage;
import org.signal.libsignal.protocol.message.PreKeySignalMessage;
import org.signal.libsignal.protocol.message.SignalMessage;
import org.signal.libsignal.protocol.state.KyberPreKeyRecord;
import org.signal.libsignal.protocol.state.PreKeyBundle;
import org.signal.libsignal.protocol.state.PreKeyRecord;
import org.signal.libsignal.protocol.state.SignedPreKeyRecord;
import org.signal.libsignal.protocol.state.impl.InMemorySignalProtocolStore;

import java.nio.charset.StandardCharsets;

/** Two imaginary people talk in memory only. Nothing is saved or sent anywhere. */
public final class CryptoSelfTest {

    public static String run() {
        try {
            SignalProtocolAddress alice = new SignalProtocolAddress("alice", 1);
            SignalProtocolAddress bob = new SignalProtocolAddress("bob", 1);
            InMemorySignalProtocolStore aliceStore = new InMemorySignalProtocolStore(IdentityKeyPair.generate(), 1001);
            InMemorySignalProtocolStore bobStore = new InMemorySignalProtocolStore(IdentityKeyPair.generate(), 2002);

            IdentityKeyPair bobIdentity = bobStore.getIdentityKeyPair();
            ECKeyPair oneTime = ECKeyPair.generate();
            ECKeyPair signed = ECKeyPair.generate();
            KEMKeyPair kyber = KEMKeyPair.generate(KEMKeyType.KYBER_1024);
            byte[] signedSignature = bobIdentity.getPrivateKey().calculateSignature(signed.getPublicKey().serialize());
            byte[] kyberSignature = bobIdentity.getPrivateKey().calculateSignature(kyber.getPublicKey().serialize());
            long now = System.currentTimeMillis();
            bobStore.storePreKey(1, new PreKeyRecord(1, oneTime));
            bobStore.storeSignedPreKey(1, new SignedPreKeyRecord(1, now, signed, signedSignature));
            bobStore.storeKyberPreKey(1, new KyberPreKeyRecord(1, now, kyber, kyberSignature));

            PreKeyBundle bundle = new PreKeyBundle(2002, 1, 1, oneTime.getPublicKey(), 1, signed.getPublicKey(),
                    signedSignature, bobIdentity.getPublicKey(), 1, kyber.getPublicKey(), kyberSignature);
            new SessionBuilder(aliceStore, bob, alice).process(bundle);

            SessionCipher aliceCipher = new SessionCipher(aliceStore, alice, bob);
            SessionCipher bobCipher = new SessionCipher(bobStore, bob, alice);

            CiphertextMessage first = aliceCipher.encrypt("Привет, Боб".getBytes(StandardCharsets.UTF_8));
            String atBob = new String(bobCipher.decrypt(new PreKeySignalMessage(first.serialize())), StandardCharsets.UTF_8);

            CiphertextMessage reply = bobCipher.encrypt("Привет, Алиса".getBytes(StandardCharsets.UTF_8));
            String atAlice = new String(aliceCipher.decrypt(new SignalMessage(reply.serialize())), StandardCharsets.UTF_8);

            boolean ok = atBob.equals("Привет, Боб") && atAlice.equals("Привет, Алиса");
            return (ok ? "Signal работает.\n\n" : "Тексты не совпали.\n\n")
                    + "Боб прочитал: " + atBob + "\n"
                    + "Алиса прочитала: " + atAlice + "\n\n"
                    + "Первый конверт: " + first.serialize().length + " байт\n"
                    + "Обычный конверт: " + reply.serialize().length + " байт";
        } catch (Throwable e) {
            return "Ошибка: " + e;
        }
    }
}
