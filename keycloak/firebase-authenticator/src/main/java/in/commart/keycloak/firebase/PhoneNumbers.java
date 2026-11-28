package in.commart.keycloak.firebase;

import java.util.LinkedHashSet;
import java.util.Set;

/** Phone-number helpers. Firebase gives E.164 ("+919876543210"); user attributes may be stored in other shapes. */
public final class PhoneNumbers {

    private PhoneNumbers() { }

    /**
     * All spellings under which the same mobile number may be stored for a user:
     * +CCnnnnnnnnnn, CCnnnnnnnnnn and the bare national number (only when the country code is the default one).
     */
    public static Set<String> variants(String e164, String defaultCountryCode) {
        Set<String> out = new LinkedHashSet<>();
        String digits = e164 == null ? "" : e164.replaceAll("[^0-9]", "");
        if (digits.isEmpty()) return out;
        out.add("+" + digits);
        out.add(digits);
        String cc = defaultCountryCode == null ? "" : defaultCountryCode.replaceAll("[^0-9]", "");
        if (!cc.isEmpty() && digits.startsWith(cc) && digits.length() > cc.length()) {
            out.add(digits.substring(cc.length()));
        }
        return out;
    }
}
