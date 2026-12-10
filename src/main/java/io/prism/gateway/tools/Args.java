package io.prism.gateway.tools;

import java.util.HashMap;
import java.util.Map;

/** Tiny "--name value" argument parser for the command-line tools. */
final class Args {

    private final Map<String, String> values = new HashMap<>();

    Args(String[] argv) {
        for (int k = 0; k < argv.length; k++) {
            String a = argv[k];
            if (!a.startsWith("--")) continue;
            String name = a.substring(2);
            int eq = name.indexOf('=');
            if (eq >= 0) values.put(name.substring(0, eq), name.substring(eq + 1));
            else if (k + 1 < argv.length && !argv[k + 1].startsWith("--")) values.put(name, argv[++k]);
            else values.put(name, "true");
        }
    }

    String get(String name, String dflt) {
        return values.getOrDefault(name, dflt);
    }

    String require(String name, String usage) {
        String v = values.get(name);
        if (v == null) {
            System.err.println("Missing --" + name + "\nUsage: " + usage);
            System.exit(2);
        }
        return v;
    }

    int getInt(String name, int dflt) {
        return values.containsKey(name) ? Integer.parseInt(values.get(name)) : dflt;
    }

    Integer getInteger(String name) {
        return values.containsKey(name) ? Integer.valueOf(values.get(name)) : null;
    }
}
