package io.github.youzixstar.tietie;

import android.nfc.cardemulation.HostApduService;
import android.os.Bundle;

import java.nio.charset.StandardCharsets;

import io.github.youzixstar.tietie.protocol.CardSession;
import io.github.youzixstar.tietie.protocol.Protocol;

/**
 * HCE side of TieTie: while a reader phone touches this one, the service acts
 * as an ISO-DEP card that hands over this phone's outbox text and accepts the
 * reader's text in the same session.
 *
 * <p>A fresh {@link CardSession} is created for every SELECT so each tap is an
 * independent exchange; the outbox is snapshotted at that moment.
 */
public class NfcCardService extends HostApduService {

    private final CardSession.Listener listener = new CardSession.Listener() {
        @Override
        public void onReceived(byte[] payload) {
            try {
                Store.get(NfcCardService.this)
                        .addReceived(new String(payload, StandardCharsets.UTF_8));
            } catch (RuntimeException ignored) {
                // Never let a storage hiccup break the NFC response.
            }
        }
    };

    private volatile CardSession session;

    @Override
    public synchronized byte[] processCommandApdu(byte[] commandApdu, Bundle extras) {
        if (commandApdu == null || commandApdu.length < 4) {
            return Protocol.statusWord(Protocol.SW_GENERIC);
        }

        CardSession current = session;
        boolean isSelect = commandApdu.length >= 4
                && commandApdu[0] == 0x00
                && commandApdu[1] == (byte) 0xA4;
        if (isSelect || current == null) {
            current = new CardSession(Store.get(this).getOutboxBytes(), listener);
            session = current;
        }
        return current.process(commandApdu);
    }

    @Override
    public synchronized void onDeactivated(int reason) {
        session = null;
    }
}
