package com.hsbc.cmb.hk.dbb.automation.framework.api.config;

import com.hsbc.cmb.hk.dbb.automation.framework.common.config.ConfigRegistry;
import org.junit.Test;

import java.lang.reflect.Field;
import java.lang.reflect.Modifier;
import java.util.ArrayList;
import java.util.List;
import java.util.regex.Pattern;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Guards the split between {@link ApiConfigPaths} (HOCON structure nodes) and
 * {@link ConfigRegistry} (overridable config keys).
 *
 * <p>Background: those two roles used to be mixed in a single enum
 * ({@code api.domain.enums.ConfigKeys}), which held both node names and real keys
 * ({@code http.connection.timeout}, {@code http.socket.timeout}). A rename or default change
 * on the registry side was therefore invisible to the enum, and the duplicate literal only
 * failed at runtime. These tests make that class of drift impossible to reintroduce silently.
 */
public class ApiConfigPathsTest {

    /** Lowercase HOCON path: dotted segments, digits and inner hyphens allowed. */
    private static final Pattern HOCON_PATH =
            Pattern.compile("^[a-z][a-z0-9]*(?:-[a-z0-9]+)*(?:\\.[a-z][a-z0-9]*(?:-[a-z0-9]+)*)*$");

    private static List<String> pathValues() throws Exception {
        List<String> values = new ArrayList<>();
        for (Field field : ApiConfigPaths.class.getDeclaredFields()) {
            int modifiers = field.getModifiers();
            if (!Modifier.isStatic(modifiers) || !Modifier.isFinal(modifiers)) {
                continue;
            }
            if (field.getType() != String.class) {
                continue;
            }
            field.setAccessible(true);
            values.add((String) field.get(null));
        }
        return values;
    }

    private static List<String> registryKeys() {
        List<String> keys = new ArrayList<>();
        for (ConfigRegistry entry : ConfigRegistry.all()) {
            keys.add(entry.key());
        }
        return keys;
    }

    @Test
    public void everyValueIsALowercaseHoconPath() throws Exception {
        List<String> values = pathValues();
        assertThat(values).isNotEmpty();
        for (String value : values) {
            assertThat(HOCON_PATH.matcher(value).matches())
                    .as("HOCON path segment expected, got: %s", value)
                    .isTrue();
        }
    }

    @Test
    public void noPathValueIsARegisteredConfigKey() throws Exception {
        List<String> keys = registryKeys();
        for (String value : pathValues()) {
            assertThat(keys)
                    .as("'%s' is a registered config key and must not live in ApiConfigPaths; "
                            + "read it through ConfigRegistry / ApiFrameworkConfig instead", value)
                    .doesNotContain(value);
        }
    }

    @Test
    public void baseUriNodeCarriesARegisteredLeafKey() {
        assertThat(ConfigRegistry.API_API_BASE_URI_DEFAULT.key())
                .as("the api.base.uri node must stay the parent of the registered default leaf")
                .startsWith(ApiConfigPaths.API_BASE_URI + ".");
    }
}