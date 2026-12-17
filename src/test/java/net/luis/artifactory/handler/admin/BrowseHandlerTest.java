package net.luis.artifactory.handler.admin;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;

class BrowseHandlerTest {
	
	@Test
	void normalizedDownloadPaths() {
		assertTrue(BrowseHandler.isNormalized("/maven/releases/net/example/lib/1.0/lib-1.0.jar"));
		assertTrue(BrowseHandler.isNormalized("/npm/npm/@scope%2fname/-/name-1.0.0.tgz"), "npm sends scoped names with an encoded slash");
		for (String path : new String[] { "/ui/../api/me", "/ui/%2e%2e/api/me", "/ui/%2E./api/me", "/npm/x/a%2f..%2f..%2fapi", "/a//b", "/a/./b", "/api;x/me", "/files/x/", "/a/%zz" }) {
			assertFalse(BrowseHandler.isNormalized(path), path);
		}
	}
	
	@Test
	void managementApiPaths() {
		assertTrue(BrowseHandler.isApi("/api/me"));
		assertTrue(BrowseHandler.isApi("/API/me"));
		assertTrue(BrowseHandler.isApi("/%61pi/me"));
		assertTrue(BrowseHandler.isApi("/api%2fme"));
		assertFalse(BrowseHandler.isApi("/files/api/me"));
		assertFalse(BrowseHandler.isApi("/apis/x"));
	}
}
