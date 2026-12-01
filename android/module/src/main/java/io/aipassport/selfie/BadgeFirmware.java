package io.aipassport.selfie;

import java.nio.charset.StandardCharsets;
import java.util.regex.Pattern;

record BadgeFirmware(int protocol, String version) {
    enum Update { NONE, BADGE, PHONE }

    static final String UPDATE_REQUIRED = "update_required";
    private static final Pattern VERSION = Pattern.compile("[0-9]{1,3}\\.[0-9]{1,3}\\.[0-9]{1,3}");
    private static final Pattern SAVED = Pattern.compile("[1-9][0-9]{0,2}:" + VERSION.pattern());

    static BadgeFirmware fromWire(byte[] bytes) {
        if (bytes == null || bytes.length < 2 || bytes.length > 33) return null;
        String version = new String(bytes, 1, bytes.length - 1, StandardCharsets.US_ASCII);
        return VERSION.matcher(version).matches() && bytes[0] != 0
                ? new BadgeFirmware(bytes[0] & 255, version) : null;
    }

    static BadgeFirmware fromSetting(String text) {
        if (text == null || !SAVED.matcher(text).matches()) return null;
        int delimiter = text.indexOf(':');
        int protocol = Integer.parseInt(text.substring(0, delimiter));
        return protocol <= 255 ? new BadgeFirmware(protocol, text.substring(delimiter + 1)) : null;
    }

    String setting() { return protocol + ":" + version; }

    static String bindingPrefix(String tag, String address) { return tag + "/" + address + "/"; }

    Update updateAdvice(String bundled, int supportedProtocol) {
        if (protocol > supportedProtocol) return Update.PHONE;
        if (protocol < supportedProtocol) return Update.BADGE;
        return compareVersion(bundled) < 0 ? Update.BADGE : Update.NONE;
    }

    private int compareVersion(String bundled) {
        String[] installed = version.split("\\.");
        String[] target = bundled.split("\\.");
        for (int i = 0; i < installed.length; i++) {
            int comparison = Integer.compare(Integer.parseInt(installed[i]), Integer.parseInt(target[i]));
            if (comparison != 0) return comparison;
        }
        return 0;
    }
}
