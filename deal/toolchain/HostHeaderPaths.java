package deal.toolchain;

import java.nio.charset.StandardCharsets;
import java.util.HexFormat;

/** Injective publication names for logical host specifiers; never normalize paths. */
public final class HostHeaderPaths {
    private static final String PREFIX = "__deal_";
    private HostHeaderPaths() {}

    public static String encode(String specifier) {
        String[] components = specifier.split("/", -1);
        for (int i = 0; i < components.length; i++) {
            String component = components[i];
            if (!component.matches("[A-Za-z_][A-Za-z0-9_]*") || component.startsWith(PREFIX))
                components[i] = PREFIX + HexFormat.of().formatHex(component.getBytes(StandardCharsets.UTF_8));
        }
        return String.join("/", components);
    }

    public static String decode(String path) {
        String[] components = path.split("/", -1);
        for (int i = 0; i < components.length; i++)
            if (components[i].startsWith(PREFIX))
                components[i] = new String(HexFormat.of().parseHex(components[i].substring(PREFIX.length())), StandardCharsets.UTF_8);
        return String.join("/", components);
    }

    public static String stem(String specifier) {
        String path = encode(specifier);
        return path.substring(path.lastIndexOf('/') + 1);
    }
}
