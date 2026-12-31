package com.apexbank.shared.scheduling;

/** The transaction reached the wake hook but could not confirm its registration. */
public final class WakeRegistrationUnavailable extends IllegalStateException {
    public WakeRegistrationUnavailable() {
        super("Wake registration could not be confirmed");
    }
}
