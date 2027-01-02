package net.luis.artifactory;

import net.luis.artifactory.util.Json;
import tools.jackson.databind.JsonNode;

import java.io.IOException;
import java.net.URI;
import java.net.http.*;

/**
 * Finds the path of a repository in the management api for the helpers of the integration tests that only know its name.<br>
 */
final class TestRepositories {
	
	private TestRepositories() {}
	
	/**
	 * @return {@code /api/repositories/{type}/{name}} of the only repository with the name
	 */
	static String path(HttpClient client, String base, String authorization, String name) throws IOException, InterruptedException {
		HttpResponse<String> response = client.send(HttpRequest.newBuilder(URI.create(base + "/api/repositories")).header("Authorization", authorization).build(), HttpResponse.BodyHandlers.ofString());
		for (JsonNode repository : Json.parse(response.body())) {
			if (repository.get("name").asString().equals(name)) {
				return "/api/repositories/" + repository.get("type").asString() + "/" + name;
			}
		}
		throw new AssertionError("No repository " + name + ": " + response.body());
	}
}
