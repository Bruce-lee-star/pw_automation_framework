package com.hsbc.cmb.hk.dbb.automation.framework.web.agent;

import java.net.URL;
import java.nio.file.Path;
import java.nio.file.Paths;

final class TestBedFixtureSupport {

    private TestBedFixtureSupport() {
    }

    static String url(Class<?> owner, String resourcePath) {
        URL resource = owner.getResource(resourcePath);
        if (resource == null) {
            throw new IllegalStateException("Test fixture is missing: " + resourcePath);
        }
        try {
            Path fixture = Paths.get(resource.toURI()).toRealPath();
            System.setProperty(RedirectValidationPolicy.FILE_ROOT_KEY, fixture.getParent().toString());
            return fixture.toUri().toString();
        } catch (Exception e) {
            throw new IllegalStateException("Cannot resolve test fixture: " + resourcePath, e);
        }
    }
}
