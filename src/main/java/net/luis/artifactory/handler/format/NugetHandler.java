package net.luis.artifactory.handler.format;

import io.javalin.http.Context;
import io.javalin.http.UploadedFile;
import net.luis.artifactory.Services;
import net.luis.artifactory.auth.AccessLevel;
import net.luis.artifactory.auth.Principal;
import net.luis.artifactory.auth.RepositoryAccess;
import net.luis.artifactory.database.SqlErrors;
import net.luis.artifactory.database.entity.*;
import net.luis.artifactory.http.HttpError;
import net.luis.artifactory.http.Requests;
import net.luis.artifactory.repository.ProxyService;
import net.luis.artifactory.repository.UpstreamPolicy;
import net.luis.artifactory.repository.RepositoryClass;
import net.luis.artifactory.repository.RepositoryType;
import net.luis.artifactory.storage.StoredBlob;
import net.luis.artifactory.util.Json;
import net.luis.artifactory.util.Versions;
import net.luis.utils.io.database.exception.SqlException;
import org.jspecify.annotations.NonNull;
import org.jspecify.annotations.Nullable;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.w3c.dom.*;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.node.ArrayNode;
import tools.jackson.databind.node.ObjectNode;

import javax.xml.XMLConstants;
import javax.xml.parsers.DocumentBuilderFactory;
import java.io.*;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.time.format.DateTimeFormatter;
import java.util.*;
import java.util.regex.Pattern;
import java.util.zip.ZipEntry;
import java.util.zip.ZipFile;

/**
 * NuGet V3 feed used by dotnet, nuget.exe and Visual Studio.<br>
 * Source url: {@code {base}/nuget/{repo}/v3/index.json}<br>
 */
public class NugetHandler extends FormatHandler {
	
	private static final Logger LOGGER = LoggerFactory.getLogger(NugetHandler.class);
	private static final int MAX_NUSPEC_SIZE = 8 * 1024 * 1024;
	private static final int MAX_DOCUMENT_SIZE = 32 * 1024 * 1024;
	private static final int MAX_TAKE = 1000;
	private static final int SEARCH_BATCH_SIZE = 100;
	private static final Pattern PACKAGE_ID = Pattern.compile("\\w+(?:[.\\-_]\\w+)*");
	private static final Pattern PACKAGE_TYPE = Pattern.compile("<(?:\\w+:)?packageType\\b[^>]*\\bname\\s*=\\s*\"([^\"]+)\"");
	/**
	 * Registration hive without SemVer 2.0.0 packages, served for the unversioned, {@code 3.0.0-rc}, {@code 3.0.0-beta} and {@code 3.4.0} types.<br>
	 */
	private static final String REGISTRATION = "registration";
	/**
	 * Registration hive with all packages, served for the {@code 3.6.0} type.<br>
	 */
	private static final String REGISTRATION_SEMVER2 = "registration-semver2";
	
	public NugetHandler(@NonNull Services services) {
		super(services);
	}
	
	private static void addResource(@NonNull ArrayNode resources, @NonNull String id, @NonNull String type) {
		resources.addObject().put("@id", id).put("@type", type);
	}
	
	@NonNull
	private static Nuspec readNuspec(@NonNull File file) throws Exception {
		try (ZipFile zip = new ZipFile(file)) {
			ZipEntry nuspecEntry = null;
			for (ZipEntry entry : Collections.list(zip.entries())) {
				if (!entry.getName().contains("/") && entry.getName().toLowerCase(Locale.ROOT).endsWith(".nuspec")) {
					nuspecEntry = entry;
					break;
				}
			}
			if (nuspecEntry == null) {
				throw new IllegalArgumentException("No .nuspec file found in package");
			}
			if (nuspecEntry.getSize() > MAX_NUSPEC_SIZE) {
				throw new IllegalArgumentException(".nuspec file is too large");
			}
			byte[] data;
			try (InputStream input = zip.getInputStream(nuspecEntry)) {
				// Bound the decompressed size, a maliciously crafted (highly compressed) .nuspec entry could otherwise
				// exhaust memory. The zip entry's declared size can be spoofed, so enforce the limit on the actual read.
				data = input.readNBytes(MAX_NUSPEC_SIZE + 1);
				if (data.length > MAX_NUSPEC_SIZE) {
					throw new IllegalArgumentException(".nuspec file exceeds the maximum supported size");
				}
			}
			return parseNuspec(data);
		}
	}
	
	/**
	 * Parses a nuspec into the metadata of a version, the nuspec of a pushed package or the nuspec an upstream serves for a cached package.<br>
	 */
	@NonNull
	private static Nuspec parseNuspec(byte @NonNull [] data) throws Exception {
		DocumentBuilderFactory factory = DocumentBuilderFactory.newInstance();
		factory.setNamespaceAware(true);
		factory.setFeature(XMLConstants.FEATURE_SECURE_PROCESSING, true);
		factory.setFeature("http://apache.org/xml/features/disallow-doctype-decl", true);
		Document document = factory.newDocumentBuilder().parse(new ByteArrayInputStream(data));
		Element metadataElement = child(document.getDocumentElement(), "metadata");
		if (metadataElement == null) {
			throw new IllegalArgumentException("Missing metadata element in .nuspec");
		}
		
		String id = childText(metadataElement, "id");
		String version = childText(metadataElement, "version");
		if (id == null || version == null) {
			throw new IllegalArgumentException("Missing id or version in .nuspec");
		}
		if (!PACKAGE_ID.matcher(id).matches()) {
			throw new IllegalArgumentException("Invalid package id: " + id);
		}
		
		ObjectNode metadata = Json.object();
		metadata.put("id", id);
		metadata.put("nuspec", new String(data, StandardCharsets.UTF_8));
		// Build metadata is dropped by the normalization, but makes the package a SemVer 2.0.0 package
		metadata.put("semVer2", isSemVer2(version));
		ArrayNode packageTypes = metadata.putArray("packageTypes");
		for (Element packageType : children(child(metadataElement, "packageTypes"), "packageType")) {
			String name = packageType.getAttribute("name").strip();
			if (!name.isEmpty()) {
				packageTypes.add(name);
			}
		}
		for (String field : List.of("description", "authors", "title", "summary", "projectUrl")) {
			String value = childText(metadataElement, field);
			if (value != null) {
				metadata.put(field, value);
			}
		}
		Element license = child(metadataElement, "license");
		if (license != null && "expression".equals(license.getAttribute("type"))) {
			metadata.put("licenseExpression", license.getTextContent().strip());
		}
		String tags = childText(metadataElement, "tags");
		if (tags != null) {
			ArrayNode array = metadata.putArray("tags");
			Arrays.stream(tags.split("[\\s,;]+")).filter(tag -> !tag.isBlank()).forEach(array::add);
		}
		metadata.set("dependencyGroups", dependencyGroups(child(metadataElement, "dependencies")));
		return new Nuspec(id, version, metadata);
	}
	
	@NonNull
	private static ArrayNode dependencyGroups(@Nullable Element dependencies) {
		ArrayNode groups = Json.array();
		if (dependencies == null) {
			return groups;
		}
		List<Element> groupElements = children(dependencies, "group");
		if (groupElements.isEmpty()) {
			ObjectNode group = groups.addObject();
			group.put("@type", "PackageDependencyGroup");
			addDependencies(group, dependencies);
			return groups;
		}
		for (Element groupElement : groupElements) {
			ObjectNode group = groups.addObject();
			group.put("@type", "PackageDependencyGroup");
			if (groupElement.hasAttribute("targetFramework")) {
				group.put("targetFramework", groupElement.getAttribute("targetFramework"));
			}
			addDependencies(group, groupElement);
		}
		return groups;
	}
	
	private static void addDependencies(@NonNull ObjectNode group, @NonNull Element parent) {
		ArrayNode array = group.putArray("dependencies");
		for (Element dependency : children(parent, "dependency")) {
			ObjectNode node = array.addObject();
			node.put("@type", "PackageDependency");
			node.put("id", dependency.getAttribute("id"));
			String range = dependency.getAttribute("version");
			node.put("range", range.isBlank() ? "(, )" : (range.startsWith("[") || range.startsWith("(") ? range : "[" + range + ", )"));
		}
	}
	
	@NonNull
	private static List<Element> children(@Nullable Element parent, @NonNull String name) {
		List<Element> result = new ArrayList<>();
		if (parent == null) {
			return result;
		}
		NodeList nodes = parent.getChildNodes();
		for (int i = 0; i < nodes.getLength(); i++) {
			if (nodes.item(i) instanceof Element element && name.equals(element.getLocalName() == null ? element.getNodeName() : element.getLocalName())) {
				result.add(element);
			}
		}
		return result;
	}
	
	@Nullable
	private static Element child(@Nullable Element parent, @NonNull String name) {
		List<Element> elements = children(parent, name);
		return elements.isEmpty() ? null : elements.getFirst();
	}
	
	@Nullable
	private static String childText(@NonNull Element parent, @NonNull String name) {
		Element element = child(parent, name);
		if (element == null) {
			return null;
		}
		String text = element.getTextContent().strip();
		return text.isEmpty() ? null : text;
	}
	
	@NonNull
	private static String normalize(@NonNull String version) {
		try {
			return Versions.normalizeNuGet(version);
		} catch (IllegalArgumentException e) {
			throw HttpError.badRequest(e.getMessage());
		}
	}
	
	/**
	 * A SemVer 2.0.0 version has a dotted prerelease label or build metadata, clients before NuGet 4.3 can not handle them.<br>
	 */
	private static boolean isSemVer2(@NonNull String version) {
		int dash = version.indexOf('-');
		int plus = version.indexOf('+');
		String prerelease = dash < 0 ? "" : version.substring(dash + 1, plus > dash ? plus : version.length());
		return plus >= 0 || prerelease.contains(".");
	}
	
	private static boolean isSemVer2(@NonNull PackageVersionEntity version) {
		return isSemVer2(version.version()) || Json.parseObject(version.metadata()).path("semVer2").asBoolean(false);
	}
	
	/**
	 * Whether a query asks for SemVer 2.0.0 packages with {@code semVerLevel=2.0.0}, they are hidden from older clients.<br>
	 */
	private static boolean includesSemVer2(@NonNull Context ctx) {
		String level = ctx.queryParam("semVerLevel");
		return level != null && Versions.SEMVER.compare(level.strip(), "2.0.0") >= 0;
	}
	
	private static boolean isListed(@NonNull PackageVersionEntity version) {
		return Json.parseObject(version.metadata()).path("listed").asBoolean(true);
	}
	
	/**
	 * Returns the package types of a version, {@code Dependency} if the nuspec declares none.<br>
	 */
	@NonNull
	private static List<String> packageTypes(@NonNull ObjectNode metadata) {
		List<String> types = new ArrayList<>();
		if (metadata.has("packageTypes")) {
			metadata.path("packageTypes").forEach(type -> types.add(type.asString()));
		} else {
			// Packages pushed before the types were recorded
			var matcher = PACKAGE_TYPE.matcher(Json.text(metadata, "nuspec", ""));
			while (matcher.find()) {
				types.add(matcher.group(1));
			}
		}
		return types.isEmpty() ? List.of("Dependency") : types;
	}
	
	private static int parseInt(@Nullable String value, int defaultValue) {
		try {
			return value == null ? defaultValue : Math.max(0, Integer.parseInt(value));
		} catch (NumberFormatException e) {
			return defaultValue;
		}
	}
	
	@NonNull
	private static String catalogUrl(@NonNull String base, @NonNull String lowerId, @NonNull PackageVersionEntity version) {
		return base + "/v3/catalog/" + lowerId + "/" + version.version() + ".json";
	}
	
	@NonNull
	private static String packageContent(@NonNull String base, @NonNull String lowerId, @NonNull PackageVersionEntity version) {
		return base + "/v3-flatcontainer/" + lowerId + "/" + version.version() + "/" + lowerId + "." + version.version() + ".nupkg";
	}
	
	@Override
	@NonNull
	public RepositoryType type() {
		return RepositoryType.NUGET;
	}
	
	@Override
	public void handle(@NonNull Context ctx, @NonNull RepositoryEntity repository, @NonNull String rawPath) throws Exception {
		List<String> segments = Requests.decodedSegments(rawPath);
		String method = Requests.method(ctx);
		boolean read = "GET".equals(method) || "HEAD".equals(method);
		RepositoryClass kind = this.classOf(repository);
		
		if (segments.size() >= 2 && (segments.subList(0, 2).equals(List.of("v3", "package")) || (segments.size() >= 3 && segments.subList(0, 3).equals(List.of("api", "v2", "package"))))) {
			if (kind != RepositoryClass.LOCAL) {
				this.authorizeAny(ctx, repository, AccessLevel.READ);
				throw readOnly();
			}
			List<String> rest = segments.subList("v3".equals(segments.getFirst()) ? 2 : 3, segments.size());
			if (rest.isEmpty() && "PUT".equals(method)) {
				this.push(ctx, repository);
			} else if (rest.size() == 2 && "DELETE".equals(method)) {
				this.setListed(ctx, repository, rest.get(0), rest.get(1), false);
			} else if (rest.size() == 2 && "POST".equals(method)) {
				this.setListed(ctx, repository, rest.get(0), rest.get(1), true);
			} else {
				throw HttpError.methodNotAllowed();
			}
			return;
		}
		if (!read) {
			throw HttpError.methodNotAllowed();
		}
		if (segments.equals(List.of("v3", "index.json")) || segments.equals(List.of("index.json"))) {
			// The service index only contains urls, nuget clients fetch it without credentials before pushing with an api key
			this.serviceIndex(ctx, repository, kind == RepositoryClass.LOCAL);
			return;
		}
		RepositoryAccess access = this.authorizeAny(ctx, repository, AccessLevel.READ);
		String base = this.repositoryUrl(ctx, repository);
		
		if (segments.size() == 3 && "v3-flatcontainer".equals(segments.getFirst()) && "index.json".equals(segments.get(2))) {
			List<String> versions = this.versions(repository, kind, access, this.readableId(access, segments.get(1)));
			if (versions.isEmpty()) {
				throw HttpError.notFound();
			}
			ObjectNode root = Json.object();
			ArrayNode array = root.putArray("versions");
			versions.forEach(array::add);
			json(ctx, 200, root);
		} else if (segments.size() == 4 && "v3-flatcontainer".equals(segments.getFirst())) {
			String lowerId = this.readableId(access, segments.get(1));
			if (!this.flatFile(ctx, repository, kind, access, lowerId, normalize(segments.get(2)).toLowerCase(Locale.ROOT), segments.get(3).toLowerCase(Locale.ROOT))) {
				throw HttpError.notFound();
			}
		} else if (segments.size() >= 4 && "v3".equals(segments.getFirst()) && List.of(REGISTRATION, REGISTRATION_SEMVER2).contains(segments.get(1))) {
			boolean semVer2 = REGISTRATION_SEMVER2.equals(segments.get(1));
			String id = this.readableId(access, segments.get(2));
			List<String> rest = segments.subList(3, segments.size()).stream().map(segment -> segment.toLowerCase(Locale.ROOT)).toList();
			ObjectNode node = this.registration(repository, kind, access, id, rest, semVer2, base);
			if (node == null) {
				throw HttpError.notFound();
			}
			json(ctx, 200, node);
		} else if (segments.size() == 4 && segments.subList(0, 2).equals(List.of("v3", "catalog")) && segments.get(3).toLowerCase(Locale.ROOT).endsWith(".json") && kind == RepositoryClass.LOCAL) {
			String file = segments.get(3).toLowerCase(Locale.ROOT);
			this.catalogEntry(ctx, repository, this.readableId(access, segments.get(2)), file.substring(0, file.length() - 5));
		} else if (segments.equals(List.of("v3", "query"))) {
			SearchQuery query = SearchQuery.of(ctx);
			ObjectNode result = switch (kind) {
				case LOCAL -> this.localSearch(repository, access, query, base);
				case REMOTE -> this.remoteSearch(repository, access, query, base);
				case VIRTUAL -> this.virtualSearch(repository, access, query, base);
			};
			if (result == null) {
				throw HttpError.of(502, "The upstream of " + repository.name() + " did not answer the search");
			}
			json(ctx, 200, result);
		} else if (segments.equals(List.of("v3", "autocomplete"))) {
			String id = ctx.queryParam("id");
			SearchQuery query = SearchQuery.of(ctx);
			ObjectNode result = switch (kind) {
				case LOCAL -> this.localAutocomplete(repository, access, query, id == null ? null : this.readableId(access, id));
				case REMOTE -> this.remoteAutocomplete(repository, access, query, id == null ? null : this.readableId(access, id));
				case VIRTUAL -> this.virtualAutocomplete(repository, access, query, id == null ? null : this.readableId(access, id));
			};
			if (result == null) {
				throw HttpError.of(502, "The upstream of " + repository.name() + " did not answer the autocomplete");
			}
			json(ctx, 200, result);
		} else {
			throw HttpError.notFound();
		}
	}
	
	/**
	 * Returns the lower case id of a package the caller may read.<br>
	 *
	 * @throws HttpError 403 if the caller may not read the package
	 */
	@NonNull
	private String readableId(@NonNull RepositoryAccess access, @NonNull String id) {
		String lowerId = id.toLowerCase(Locale.ROOT);
		if (!access.allows(AccessLevel.READ, lowerId)) {
			throw access.forbidden(AccessLevel.READ, lowerId);
		}
		return lowerId;
	}
	
	/**
	 * Serves the service index, a remote or virtual feed has no publish resource because it is read only.<br>
	 */
	private void serviceIndex(@NonNull Context ctx, @NonNull RepositoryEntity repository, boolean publish) {
		String base = this.repositoryUrl(ctx, repository);
		ObjectNode root = Json.object();
		root.put("version", "3.0.0");
		ArrayNode resources = root.putArray("resources");
		addResource(resources, base + "/v3-flatcontainer/", "PackageBaseAddress/3.0.0");
		for (String type : List.of("RegistrationsBaseUrl", "RegistrationsBaseUrl/3.0.0-rc", "RegistrationsBaseUrl/3.0.0-beta", "RegistrationsBaseUrl/3.4.0")) {
			addResource(resources, base + "/v3/" + REGISTRATION + "/", type);
		}
		addResource(resources, base + "/v3/" + REGISTRATION_SEMVER2 + "/", "RegistrationsBaseUrl/3.6.0");
		for (String type : List.of("SearchQueryService", "SearchQueryService/3.0.0-rc", "SearchQueryService/3.0.0-beta", "SearchQueryService/3.5.0")) {
			addResource(resources, base + "/v3/query", type);
		}
		for (String type : List.of("SearchAutocompleteService", "SearchAutocompleteService/3.0.0-rc", "SearchAutocompleteService/3.0.0-beta")) {
			addResource(resources, base + "/v3/autocomplete", type);
		}
		if (publish) {
			addResource(resources, base + "/v3/package", "PackagePublish/2.0.0");
		}
		json(ctx, 200, root);
	}
	
	@NonNull
	private List<PackageVersionEntity> sortedVersions(@NonNull RepositoryEntity repository, @NonNull String lowerId) throws Exception {
		List<PackageVersionEntity> versions = new ArrayList<>(this.services.packages().versions(repository.name(), lowerId));
		versions.sort(Comparator.comparing(PackageVersionEntity::version, Versions.SEMVER));
		return versions;
	}
	
	/**
	 * Returns the versions of the flat container, a virtual feed lists the versions of all members that allow the caller to read the package.<br>
	 */
	@NonNull
	private List<String> versions(@NonNull RepositoryEntity repository, @NonNull RepositoryClass kind, @NonNull RepositoryAccess access, @NonNull String lowerId) throws Exception {
		return switch (kind) {
			case LOCAL -> this.sortedVersions(repository, lowerId).stream().map(PackageVersionEntity::version).toList();
			case REMOTE -> this.remoteVersions(repository, lowerId);
			case VIRTUAL -> {
				SortedSet<String> versions = new TreeSet<>(Versions.SEMVER);
				for (RepositoryAccess member : this.members(repository, access.principal(), lowerId)) {
					versions.addAll(this.versions(member.repository(), this.classOf(member.repository()), member, lowerId));
				}
				yield List.copyOf(versions);
			}
		};
	}
	
	/**
	 * Serves a package or its nuspec from the flat container, a virtual feed serves the file of the first member that has the version.<br>
	 *
	 * @return true if the request was served
	 */
	private boolean flatFile(@NonNull Context ctx, @NonNull RepositoryEntity repository, @NonNull RepositoryClass kind, @NonNull RepositoryAccess access, @NonNull String lowerId, @NonNull String lowerVersion, @NonNull String file) throws Exception {
		switch (kind) {
			case LOCAL -> {
				if (file.endsWith(".nuspec")) {
					PackageVersionEntity entity = this.services.packages().get(repository.name(), lowerId, lowerVersion);
					if (entity == null) {
						return false;
					}
					serveNuspec(ctx, lowerId, Json.text(Json.parseObject(entity.metadata()), "nuspec", ""));
					return true;
				}
				FileEntity entity = this.services.artifacts().get(repository.name(), lowerId + "/" + lowerVersion + "/" + file);
				if (entity == null) {
					return false;
				}
				this.services.artifacts().serve(ctx, entity, "application/octet-stream");
				return true;
			}
			case REMOTE -> {
				return this.remoteFlatFile(ctx, repository, lowerId, lowerVersion, file);
			}
			case VIRTUAL -> {
				for (RepositoryAccess member : this.members(repository, access.principal(), lowerId)) {
					if (this.flatFile(ctx, member.repository(), this.classOf(member.repository()), member, lowerId, lowerVersion, file)) {
						return true;
					}
				}
				return false;
			}
		}
		return false;
	}
	
	/**
	 * The nuspec is uploaded content, it is served as a download so a browser never renders it (xml may embed xhtml script).<br>
	 */
	private static void serveNuspec(@NonNull Context ctx, @NonNull String lowerId, @NonNull String nuspec) {
		ctx.header("Content-Disposition", "attachment; filename=\"" + lowerId + ".nuspec\"");
		ctx.status(200).contentType("application/xml").result(nuspec);
	}
	
	/**
	 * Returns a document of the registrations: the index of a package ({@code index.json}) or a leaf ({@code {version}.json}),
	 * and for a remote feed also the pages its upstream references from the index.<br>
	 *
	 * @param rest The path below the package
	 * @return The document, null if it does not exist
	 */
	@Nullable
	private ObjectNode registration(@NonNull RepositoryEntity repository, @NonNull RepositoryClass kind, @NonNull RepositoryAccess access, @NonNull String lowerId, @NonNull List<String> rest, boolean semVer2, @NonNull String base) throws Exception {
		if (kind == RepositoryClass.REMOTE) {
			return this.remoteRegistration(repository, lowerId, String.join("/", rest), semVer2, base);
		}
		if (rest.size() != 1 || !rest.getFirst().endsWith(".json")) {
			return null;
		}
		String file = rest.getFirst();
		if ("index.json".equals(file)) {
			List<ObjectNode> leaves = kind == RepositoryClass.LOCAL ? this.localLeaves(repository, lowerId, semVer2, base) : this.virtualLeaves(repository, access, lowerId, semVer2, base);
			return leaves.isEmpty() ? null : registrationIndex(base, lowerId, semVer2, leaves);
		}
		String version = normalize(file.substring(0, file.length() - 5)).toLowerCase(Locale.ROOT);
		if (kind == RepositoryClass.LOCAL) {
			return this.localLeaf(repository, lowerId, version, semVer2, base);
		}
		for (RepositoryAccess member : this.members(repository, access.principal(), lowerId)) {
			ObjectNode leaf = this.registration(member.repository(), this.classOf(member.repository()), member, lowerId, rest, semVer2, base);
			if (leaf != null) {
				return leaf;
			}
		}
		return null;
	}
	
	/**
	 * Builds a registration index with all versions inlined in one page.<br>
	 *
	 * @param leaves The items of the page, sorted by version
	 */
	@NonNull
	private static ObjectNode registrationIndex(@NonNull String base, @NonNull String lowerId, boolean semVer2, @NonNull List<ObjectNode> leaves) {
		String indexUrl = base + "/v3/" + (semVer2 ? REGISTRATION_SEMVER2 : REGISTRATION) + "/" + lowerId + "/index.json";
		String lower = leafVersion(leaves.getFirst());
		String upper = leafVersion(leaves.getLast());
		ObjectNode root = Json.object();
		root.put("@id", indexUrl);
		root.put("count", 1);
		ObjectNode page = root.putArray("items").addObject();
		page.put("@id", indexUrl + "#page/" + lower + "/" + upper);
		page.put("count", leaves.size());
		page.put("lower", lower);
		page.put("upper", upper);
		page.put("parent", indexUrl);
		ArrayNode items = page.putArray("items");
		leaves.forEach(items::add);
		return root;
	}
	
	/**
	 * Returns the version of an item of a registration page, from its catalog entry.<br>
	 */
	@NonNull
	private static String leafVersion(@NonNull JsonNode leaf) {
		return Json.text(leaf.path("catalogEntry"), "version", "");
	}
	
	/**
	 * Builds the items of the registration page of a package of a local feed.<br>
	 */
	@NonNull
	private List<ObjectNode> localLeaves(@NonNull RepositoryEntity repository, @NonNull String lowerId, boolean semVer2, @NonNull String base) throws Exception {
		String hive = base + "/v3/" + (semVer2 ? REGISTRATION_SEMVER2 : REGISTRATION) + "/";
		List<ObjectNode> leaves = new ArrayList<>();
		for (PackageVersionEntity version : this.sortedVersions(repository, lowerId)) {
			if (!semVer2 && isSemVer2(version)) {
				continue;
			}
			ObjectNode leaf = Json.object();
			leaf.put("@id", hive + lowerId + "/" + version.version() + ".json");
			leaf.put("@type", "Package");
			// A registration page embeds the catalog entry, the leaf only links it
			leaf.set("catalogEntry", this.catalogEntryNode(base, lowerId, version));
			leaf.put("packageContent", packageContent(base, lowerId, version));
			leaf.put("registration", hive + lowerId + "/index.json");
			leaves.add(leaf);
		}
		return leaves;
	}
	
	@Nullable
	private ObjectNode localLeaf(@NonNull RepositoryEntity repository, @NonNull String lowerId, @NonNull String version, boolean semVer2, @NonNull String base) throws Exception {
		PackageVersionEntity entity = this.services.packages().get(repository.name(), lowerId, version);
		if (entity == null || (!semVer2 && isSemVer2(entity))) {
			return null;
		}
		String hive = base + "/v3/" + (semVer2 ? REGISTRATION_SEMVER2 : REGISTRATION) + "/";
		ObjectNode leaf = Json.object();
		leaf.put("@id", hive + lowerId + "/" + entity.version() + ".json");
		leaf.putArray("@type").add("Package").add("http://schema.nuget.org/catalog#Permalink");
		leaf.put("catalogEntry", catalogUrl(base, lowerId, entity));
		leaf.put("listed", isListed(entity));
		leaf.put("packageContent", packageContent(base, lowerId, entity));
		leaf.put("published", DateTimeFormatter.ISO_INSTANT.format(entity.createdAt()));
		leaf.put("registration", hive + lowerId + "/index.json");
		return leaf;
	}
	
	private void catalogEntry(@NonNull Context ctx, @NonNull RepositoryEntity repository, @NonNull String lowerId, @NonNull String version) throws Exception {
		PackageVersionEntity entity = this.services.packages().get(repository.name(), lowerId, normalize(version).toLowerCase(Locale.ROOT));
		if (entity == null) {
			throw HttpError.notFound();
		}
		json(ctx, 200, this.catalogEntryNode(this.repositoryUrl(ctx, repository), lowerId, entity));
	}
	
	@NonNull
	private ObjectNode catalogEntryNode(@NonNull String base, @NonNull String lowerId, @NonNull PackageVersionEntity version) {
		ObjectNode metadata = Json.parseObject(version.metadata());
		ObjectNode entry = Json.object();
		entry.put("@id", catalogUrl(base, lowerId, version));
		entry.put("@type", "PackageDetails");
		entry.put("id", Json.text(metadata, "id", lowerId));
		entry.put("version", Json.text(metadata, "version", version.version()));
		entry.put("description", Json.text(metadata, "description", ""));
		entry.put("authors", Json.text(metadata, "authors", ""));
		entry.put("title", Json.text(metadata, "title", ""));
		entry.put("summary", Json.text(metadata, "summary", ""));
		entry.put("projectUrl", Json.text(metadata, "projectUrl", ""));
		entry.put("licenseExpression", Json.text(metadata, "licenseExpression", ""));
		entry.put("listed", metadata.path("listed").asBoolean(true));
		entry.put("published", DateTimeFormatter.ISO_INSTANT.format(version.createdAt()));
		entry.put("packageContent", packageContent(base, lowerId, version));
		if (metadata.has("tags")) {
			entry.set("tags", metadata.get("tags"));
		}
		entry.set("dependencyGroups", metadata.has("dependencyGroups") ? metadata.get("dependencyGroups") : Json.array());
		return entry;
	}
	
	/**
	 * Searches the packages of a local feed the caller may read, the others are neither found nor counted.<br>
	 */
	@NonNull
	private ObjectNode localSearch(@NonNull RepositoryEntity repository, @NonNull RepositoryAccess access, @NonNull SearchQuery search, @NonNull String base) throws Exception {
		String query = search.query();
		String hive = base + "/v3/" + (search.semVer2() ? REGISTRATION_SEMVER2 : REGISTRATION) + "/";
		
		// Versions are loaded for a batch of packages at a time, only the requested page is kept in memory
		List<ObjectNode> results = new ArrayList<>();
		int totalHits = 0;
		List<String> names = this.services.packages().packageNames(repository.name()).stream().filter(name -> access.allows(AccessLevel.READ, name)).toList();
		Map<String, List<PackageVersionEntity>> versionsByName = Map.of();
		for (int index = 0; index < names.size(); index++) {
			if (index % SEARCH_BATCH_SIZE == 0) {
				versionsByName = this.services.packages().versions(repository.name(), names.subList(index, Math.min(names.size(), index + SEARCH_BATCH_SIZE)));
			}
			String lowerId = names.get(index);
			List<PackageVersionEntity> versions = versionsByName.getOrDefault(lowerId, List.of()).stream()
				.filter(NugetHandler::isListed)
				.filter(version -> search.prerelease() || !Versions.isPrerelease(version.version()))
				.filter(version -> search.semVer2() || !isSemVer2(version))
				.sorted(Comparator.comparing(PackageVersionEntity::version, Versions.SEMVER))
				.toList();
			if (versions.isEmpty()) {
				continue;
			}
			ObjectNode latest = Json.parseObject(versions.getLast().metadata());
			String id = Json.text(latest, "id", lowerId);
			String description = Json.text(latest, "description", "");
			if (!query.isEmpty() && !id.toLowerCase(Locale.ROOT).contains(query) && !description.toLowerCase(Locale.ROOT).contains(query)) {
				continue;
			}
			List<String> packageTypes = packageTypes(latest);
			if (search.packageType() != null && packageTypes.stream().noneMatch(search.packageType()::equalsIgnoreCase)) {
				continue;
			}
			if (totalHits++ < search.skip() || results.size() >= search.take()) {
				continue;
			}
			
			ObjectNode result = Json.object();
			result.put("@id", hive + lowerId + "/index.json");
			result.put("@type", "Package");
			result.put("registration", hive + lowerId + "/index.json");
			result.put("id", id);
			result.put("version", Json.text(latest, "version", versions.getLast().version()));
			result.put("description", description);
			result.put("summary", Json.text(latest, "summary", ""));
			result.put("title", Json.text(latest, "title", id));
			result.putArray("authors").add(Json.text(latest, "authors", ""));
			result.put("totalDownloads", 0);
			result.put("verified", false);
			ArrayNode typeArray = result.putArray("packageTypes");
			packageTypes.forEach(type -> typeArray.addObject().put("name", type));
			ArrayNode versionArray = result.putArray("versions");
			for (PackageVersionEntity version : versions) {
				versionArray.addObject()
					.put("version", Json.text(Json.parseObject(version.metadata()), "version", version.version()))
					.put("downloads", 0)
					.put("@id", base + "/v3/registration/" + lowerId + "/" + version.version() + ".json");
			}
			results.add(result);
		}
		
		ObjectNode root = Json.object();
		root.put("totalHits", totalHits);
		ArrayNode data = root.putArray("data");
		results.forEach(data::add);
		return root;
	}
	
	/**
	 * Lists package ids or the versions of a package of a local feed, unlisted versions are never listed and prerelease and SemVer 2.0.0 versions only on request.<br>
	 *
	 * @param lowerId The package whose versions are listed, null to list package ids
	 */
	@NonNull
	private ObjectNode localAutocomplete(@NonNull RepositoryEntity repository, @NonNull RepositoryAccess access, @NonNull SearchQuery search, @Nullable String lowerId) throws Exception {
		java.util.function.Predicate<PackageVersionEntity> visible = version -> isListed(version)
			&& (search.prerelease() || !Versions.isPrerelease(version.version()))
			&& (search.semVer2() || !isSemVer2(version));
		
		ObjectNode root = Json.object();
		ArrayNode data = root.putArray("data");
		if (lowerId != null) {
			this.sortedVersions(repository, lowerId).stream()
				.filter(visible)
				.forEach(version -> data.add(Json.text(Json.parseObject(version.metadata()), "version", version.version())));
			root.put("totalHits", data.size());
			return root;
		}
		
		List<String> names = this.services.packages().packageNames(repository.name()).stream().filter(name -> name.contains(search.query()) && access.allows(AccessLevel.READ, name)).toList();
		int totalHits = 0;
		for (int index = 0; index < names.size(); index += SEARCH_BATCH_SIZE) {
			Map<String, List<PackageVersionEntity>> versionsByName = this.services.packages().versions(repository.name(), names.subList(index, Math.min(names.size(), index + SEARCH_BATCH_SIZE)));
			for (String name : names.subList(index, Math.min(names.size(), index + SEARCH_BATCH_SIZE))) {
				List<PackageVersionEntity> versions = versionsByName.getOrDefault(name, List.of()).stream().filter(visible).toList();
				if (versions.isEmpty()) {
					continue;
				}
				if (totalHits++ >= search.skip() && data.size() < search.take()) {
					data.add(Json.text(Json.parseObject(versions.getLast().metadata()), "id", name));
				}
			}
		}
		root.put("totalHits", totalHits);
		return root;
	}
	
	//region Remote and virtual feeds
	
	/**
	 * Replaces the upstream urls in a document of an upstream with the urls of this server, the urls of the registrations and of the flat container.<br>
	 * Other urls, such as those of the catalog, stay as they are, clients do not read them to restore a package.<br>
	 */
	static void rewrite(@NonNull JsonNode node, @NonNull Map<String, String> prefixes) {
		if (node instanceof ObjectNode object) {
			for (Map.Entry<String, JsonNode> entry : object.properties()) {
				if (entry.getValue().isString()) {
					String value = entry.getValue().asString();
					for (Map.Entry<String, String> prefix : prefixes.entrySet()) {
						if (value.startsWith(prefix.getKey())) {
							object.put(entry.getKey(), prefix.getValue() + value.substring(prefix.getKey().length()));
							break;
						}
					}
				} else {
					rewrite(entry.getValue(), prefixes);
				}
			}
		} else if (node instanceof ArrayNode array) {
			for (int i = 0; i < array.size(); i++) {
				if (array.get(i).isString()) {
					String value = array.get(i).asString();
					for (Map.Entry<String, String> prefix : prefixes.entrySet()) {
						if (value.startsWith(prefix.getKey())) {
							array.set(i, prefix.getValue() + value.substring(prefix.getKey().length()));
							break;
						}
					}
				} else {
					rewrite(array.get(i), prefixes);
				}
			}
		}
	}
	
	/**
	 * Returns the key of a version that identifies it within a package, its normalized form in lower case.<br>
	 */
	@NonNull
	private static String versionKey(@NonNull String version) {
		try {
			return Versions.normalizeNuGet(version).toLowerCase(Locale.ROOT);
		} catch (IllegalArgumentException e) {
			return version.toLowerCase(Locale.ROOT);
		}
	}
	
	/**
	 * Reads the resources of the service index of the upstream of a remote feed.<br>
	 *
	 * @return The resources, null if the upstream has no service index
	 */
	@Nullable
	private Upstream upstream(@NonNull RepositoryEntity repository) throws Exception {
		RemoteConfigEntity remote = this.remoteConfig(repository);
		RemoteContent.Document document = this.remoteContent.document(repository, remote, "index.json", URI.create(remote.url()), Map.of("Accept", "application/json"), MAX_DOCUMENT_SIZE);
		if (document == null) {
			return null;
		}
		Map<String, String> resources = new HashMap<>();
		for (JsonNode resource : Json.parseObject(document.content()).path("resources")) {
			String id = Json.text(resource, "@id");
			String type = Json.text(resource, "@type");
			if (id != null && type != null) {
				try {
					resources.putIfAbsent(type, document.uri().resolve(id).toString());
				} catch (IllegalArgumentException ignored) {}
			}
		}
		String flat = firstResource(resources, "PackageBaseAddress/3.0.0");
		String registrations = firstResource(resources, "RegistrationsBaseUrl/3.4.0", "RegistrationsBaseUrl", "RegistrationsBaseUrl/3.0.0-rc", "RegistrationsBaseUrl/3.0.0-beta");
		String registrationsSemVer2 = firstResource(resources, "RegistrationsBaseUrl/3.6.0", "RegistrationsBaseUrl/Versioned");
		String search = firstResource(resources, "SearchQueryService/3.5.0", "SearchQueryService", "SearchQueryService/3.0.0-rc", "SearchQueryService/3.0.0-beta");
		String autocomplete = firstResource(resources, "SearchAutocompleteService/3.5.0", "SearchAutocompleteService", "SearchAutocompleteService/3.0.0-rc", "SearchAutocompleteService/3.0.0-beta");
		return new Upstream(remote, withSlash(flat), withSlash(registrations), withSlash(registrationsSemVer2 == null ? registrations : registrationsSemVer2), search, autocomplete);
	}
	
	@Nullable
	private static String firstResource(@NonNull Map<String, String> resources, @NonNull String @NonNull ... types) {
		for (String type : types) {
			if (resources.containsKey(type)) {
				return resources.get(type);
			}
		}
		return null;
	}
	
	@Nullable
	private static String withSlash(@Nullable String url) {
		return url == null || url.endsWith("/") ? url : url + "/";
	}
	
	/**
	 * Returns the versions an upstream lists in its flat container, in lower case.<br>
	 */
	@NonNull
	private List<String> remoteVersions(@NonNull RepositoryEntity repository, @NonNull String lowerId) throws Exception {
		Upstream upstream = this.upstream(repository);
		if (upstream == null || upstream.flat() == null) {
			return List.of();
		}
		URI uri = URI.create(upstream.flat() + ProxyService.encodeSegment(lowerId) + "/index.json");
		RemoteContent.Document document = this.remoteContent.document(repository, upstream.remote(), "flat/" + lowerId, uri, Map.of("Accept", "application/json"), MAX_DOCUMENT_SIZE);
		if (document == null) {
			return List.of();
		}
		List<String> versions = new ArrayList<>();
		for (JsonNode version : Json.parseObject(document.content()).path("versions")) {
			if (version.isString()) {
				versions.add(version.asString().toLowerCase(Locale.ROOT));
			}
		}
		return versions;
	}
	
	/**
	 * Serves a package or nuspec of a remote feed, only of a version its flat container lists.<br>
	 * A cached package is recorded with the metadata of its nuspec, so it shows up like a pushed package.<br>
	 */
	private boolean remoteFlatFile(@NonNull Context ctx, @NonNull RepositoryEntity repository, @NonNull String lowerId, @NonNull String lowerVersion, @NonNull String file) throws Exception {
		boolean nuspec = file.equals(lowerId + ".nuspec");
		if (!nuspec && !file.equals(lowerId + "." + lowerVersion + ".nupkg")) {
			return false;
		}
		String path = lowerId + "/" + lowerVersion + "/" + file;
		FileEntity cached = nuspec ? null : this.services.artifacts().get(repository.name(), path);
		if (cached != null) {
			this.services.artifacts().serve(ctx, cached, "application/octet-stream");
			return true;
		}
		Upstream upstream = this.upstream(repository);
		if (upstream == null || upstream.flat() == null || !this.remoteVersions(repository, lowerId).contains(lowerVersion)) {
			return false;
		}
		String folder = upstream.flat() + ProxyService.encodeSegment(lowerId) + "/" + ProxyService.encodeSegment(lowerVersion) + "/";
		RemoteContent.Document document = this.remoteContent.document(repository, upstream.remote(), "nuspec/" + lowerId + "/" + lowerVersion,
			URI.create(folder + ProxyService.encodeSegment(lowerId + ".nuspec")), Map.of(), MAX_NUSPEC_SIZE);
		if (nuspec) {
			if (document == null) {
				return false;
			}
			serveNuspec(ctx, lowerId, document.content());
			return true;
		}
		ObjectNode metadata;
		try {
			metadata = document == null ? Json.object() : parseNuspec(document.content().getBytes(StandardCharsets.UTF_8)).metadata();
		} catch (Exception e) {
			metadata = Json.object();
		}
		metadata.put("id", Json.text(metadata, "id", lowerId));
		metadata.put("version", lowerVersion);
		metadata.put("listed", true);
		RemoteContent.CachedVersion version = new RemoteContent.CachedVersion(lowerId, lowerVersion, Json.write(metadata), null);
		// The digests are only needed for a package that is fetched to be cached, a cached package is served even if the catalog is unreachable
		boolean fetched = upstream.remote().cacheEnabled() && this.services.artifacts().get(repository.name(), path) == null;
		return this.remoteContent.serveArtifact(ctx, repository, upstream.remote(), path, URI.create(folder + ProxyService.encodeSegment(file)), version,
			fetched ? this.packageDigests(repository, upstream, lowerId, lowerVersion) : Map.of());
	}
	
	/**
	 * The digest the registration of a remote feed declares for a package, the {@code packageHash} of its catalog entry,
	 * which is read from the catalog leaf if the registration only links it, so a package is only cached if it matches.<br>
	 * A package whose registration links a catalog leaf that can not be read is not fetched, it would otherwise be cached unchecked and served from then on.<br>
	 *
	 * @return The hex digest by algorithm, empty if the upstream declares none
	 * @throws HttpError 502 if the registration links a catalog leaf that can not be read
	 */
	@NonNull
	private Map<String, String> packageDigests(@NonNull RepositoryEntity repository, @NonNull Upstream upstream, @NonNull String lowerId, @NonNull String lowerVersion) throws Exception {
		boolean semVer2 = upstream.registrationsSemVer2() != null;
		if (!semVer2 && upstream.registrations() == null) {
			return Map.of();
		}
		for (ObjectNode leaf : this.remoteLeaves(repository, lowerId, semVer2, "")) {
			if (!versionKey(leafVersion(leaf)).equals(versionKey(lowerVersion))) {
				continue;
			}
			JsonNode entry = leaf.path("catalogEntry");
			if (!entry.has("packageHash")) {
				String url = entry.isString() ? entry.asString() : Json.text(entry, "@id");
				URI uri;
				try {
					uri = url == null ? null : URI.create(url);
				} catch (IllegalArgumentException e) {
					uri = null;
				}
				if (uri != null && UpstreamPolicy.isHttp(uri)) {
					RemoteContent.Document catalog = this.remoteContent.document(repository, upstream.remote(), "catalog/" + lowerId + "/" + lowerVersion, uri, Map.of("Accept", "application/json"), MAX_DOCUMENT_SIZE);
					// A document that is no json object is parsed as an empty one
					entry = catalog == null ? null : Json.parseObject(catalog.content());
					if (entry == null || entry.isEmpty()) {
						LOGGER.warn("The catalog entry {} of {} {} in the upstream of {} can not be read, the package is not fetched", uri, lowerId, lowerVersion, repository.name());
						throw HttpError.of(502, "The catalog entry of " + lowerId + " " + lowerVersion + " can not be read from the upstream, the package can not be checked");
					}
				} else if (url != null) {
					LOGGER.info("The catalog entry of {} {} in the upstream of {} has no http url ({}), the package is cached without a hash check", lowerId, lowerVersion, repository.name(), url);
				}
			}
			String hash = Json.text(entry, "packageHash");
			String algorithm = Json.text(entry, "packageHashAlgorithm", "SHA512").toLowerCase(Locale.ROOT).replace("-", "");
			if (hash == null || !List.of("sha512", "sha256", "sha1").contains(algorithm)) {
				LOGGER.info("The upstream of {} declares no usable package hash for {} {}, the package is cached without a hash check", repository.name(), lowerId, lowerVersion);
				return Map.of();
			}
			try {
				return Map.of(algorithm, HexFormat.of().formatHex(Base64.getDecoder().decode(hash)));
			} catch (IllegalArgumentException e) {
				LOGGER.info("The package hash of {} {} in the upstream of {} is not base64, the package is cached without a hash check", lowerId, lowerVersion, repository.name());
				return Map.of();
			}
		}
		return Map.of();
	}
	
	/**
	 * The url prefixes of an upstream and the urls of this server that replace them.<br>
	 * An upstream that serves both registration hives at one url is mapped to the hive of the request.<br>
	 */
	@NonNull
	private static Map<String, String> prefixes(@NonNull Upstream upstream, @NonNull String base, boolean semVer2) {
		Map<String, String> prefixes = new LinkedHashMap<>();
		String requested = semVer2 ? upstream.registrationsSemVer2() : upstream.registrations();
		String other = semVer2 ? upstream.registrations() : upstream.registrationsSemVer2();
		if (requested != null) {
			prefixes.put(requested, base + "/v3/" + (semVer2 ? REGISTRATION_SEMVER2 : REGISTRATION) + "/");
		}
		if (other != null) {
			prefixes.putIfAbsent(other, base + "/v3/" + (semVer2 ? REGISTRATION : REGISTRATION_SEMVER2) + "/");
		}
		if (upstream.flat() != null) {
			prefixes.put(upstream.flat(), base + "/v3-flatcontainer/");
		}
		return prefixes;
	}
	
	/**
	 * Fetches a document of the registrations of an upstream without rewriting its urls.<br>
	 *
	 * @param relative The path below the registrations base url, e.g. {@code {id}/index.json}
	 */
	@Nullable
	private ObjectNode upstreamRegistration(@NonNull RepositoryEntity repository, @NonNull Upstream upstream, @NonNull String relative, boolean semVer2) throws Exception {
		String hive = semVer2 ? upstream.registrationsSemVer2() : upstream.registrations();
		List<String> segments = Arrays.asList(relative.split("/"));
		if (hive == null || segments.stream().anyMatch(segment -> segment.isEmpty() || ".".equals(segment) || "..".equals(segment))) {
			return null;
		}
		URI uri = URI.create(hive + String.join("/", segments.stream().map(ProxyService::encodeSegment).toList()));
		String key = (semVer2 ? REGISTRATION_SEMVER2 : REGISTRATION) + "/" + relative;
		RemoteContent.Document document = this.remoteContent.document(repository, upstream.remote(), key, uri, Map.of("Accept", "application/json"), MAX_DOCUMENT_SIZE);
		if (document == null) {
			return null;
		}
		ObjectNode node = Json.parseObject(document.content());
		return node.isEmpty() ? null : node;
	}
	
	/**
	 * Returns a document of the registrations of a remote feed with the urls of this server.<br>
	 */
	@Nullable
	private ObjectNode remoteRegistration(@NonNull RepositoryEntity repository, @NonNull String lowerId, @NonNull String rest, boolean semVer2, @NonNull String base) throws Exception {
		Upstream upstream = this.upstream(repository);
		if (upstream == null) {
			return null;
		}
		ObjectNode node = this.upstreamRegistration(repository, upstream, lowerId + "/" + rest, semVer2);
		if (node != null) {
			rewrite(node, prefixes(upstream, base, semVer2));
		}
		return node;
	}
	
	/**
	 * Returns the items of all registration pages of a package of a remote feed with the urls of the virtual feed,
	 * the pages an upstream only references from the index are fetched.<br>
	 */
	@NonNull
	private List<ObjectNode> remoteLeaves(@NonNull RepositoryEntity repository, @NonNull String lowerId, boolean semVer2, @NonNull String base) throws Exception {
		Upstream upstream = this.upstream(repository);
		ObjectNode index = upstream == null ? null : this.upstreamRegistration(repository, upstream, lowerId + "/index.json", semVer2);
		if (index == null) {
			return List.of();
		}
		String hive = Objects.requireNonNull(semVer2 ? upstream.registrationsSemVer2() : upstream.registrations());
		List<ObjectNode> leaves = new ArrayList<>();
		for (JsonNode page : index.path("items")) {
			JsonNode items = page.get("items");
			if (items == null) {
				// Only pages below the registrations of the upstream are fetched, a page elsewhere is not a link of this package
				String id = Json.text(page, "@id");
				ObjectNode fetched = id == null || !id.startsWith(hive) ? null : this.upstreamRegistration(repository, upstream, id.substring(hive.length()), semVer2);
				items = fetched == null ? null : fetched.get("items");
			}
			if (items == null) {
				continue;
			}
			for (JsonNode item : items) {
				if (item instanceof ObjectNode leaf) {
					leaves.add(leaf);
				}
			}
		}
		Map<String, String> prefixes = prefixes(upstream, base, semVer2);
		leaves.forEach(leaf -> rewrite(leaf, prefixes));
		return leaves;
	}
	
	/**
	 * Merges the registration items of the members of a virtual feed that allow the caller to read the package, a version found in several members is taken from the first.<br>
	 */
	@NonNull
	private List<ObjectNode> virtualLeaves(@NonNull RepositoryEntity repository, @NonNull RepositoryAccess access, @NonNull String lowerId, boolean semVer2, @NonNull String base) throws Exception {
		Map<String, ObjectNode> leaves = new LinkedHashMap<>();
		for (RepositoryAccess member : this.members(repository, access.principal(), lowerId)) {
			List<ObjectNode> memberLeaves = this.classOf(member.repository()) == RepositoryClass.LOCAL ? this.localLeaves(member.repository(), lowerId, semVer2, base) : this.remoteLeaves(member.repository(), lowerId, semVer2, base);
			for (ObjectNode leaf : memberLeaves) {
				String version = leafVersion(leaf);
				if (!version.isEmpty()) {
					leaves.putIfAbsent(versionKey(version), leaf);
				}
			}
		}
		List<ObjectNode> sorted = new ArrayList<>(leaves.values());
		sorted.sort(Comparator.comparing(NugetHandler::leafVersion, Versions.SEMVER));
		return sorted;
	}
	
	/**
	 * Fetches a json document of an upstream that is not cached, a search or an autocomplete.<br>
	 */
	@Nullable
	private ObjectNode upstreamQuery(@NonNull RemoteConfigEntity remote, @NonNull String url, @NonNull SearchQuery search, @Nullable String id) {
		StringBuilder query = new StringBuilder();
		if (id != null) {
			query.append("id=").append(encode(id));
		} else {
			query.append("q=").append(encode(search.query())).append("&skip=").append(search.skip()).append("&take=").append(search.take());
			if (search.packageType() != null) {
				query.append("&packageType=").append(encode(search.packageType()));
			}
		}
		query.append("&prerelease=").append(search.prerelease());
		if (search.semVer2()) {
			query.append("&semVerLevel=2.0.0");
		}
		URI uri;
		try {
			uri = URI.create(url + (url.contains("?") ? "&" : "?") + query);
		} catch (IllegalArgumentException e) {
			return null;
		}
		try (ProxyService.Response response = this.services.proxy().open(remote, uri, Map.of("Accept", "application/json", "Accept-Encoding", "gzip"))) {
			if (response == null) {
				return null;
			}
			return Json.parseObject(new String(response.body().readNBytes(MAX_DOCUMENT_SIZE), StandardCharsets.UTF_8));
		} catch (IOException e) {
			return null;
		}
	}
	
	@NonNull
	private static String encode(@NonNull String value) {
		return java.net.URLEncoder.encode(value, StandardCharsets.UTF_8);
	}
	
	/**
	 * Passes a search to the upstream of a remote feed, the packages the caller may not read are removed from the result.<br>
	 *
	 * @return The result, null if the upstream did not answer
	 */
	@Nullable
	private ObjectNode remoteSearch(@NonNull RepositoryEntity repository, @NonNull RepositoryAccess access, @NonNull SearchQuery search, @NonNull String base) throws Exception {
		Upstream upstream = this.upstream(repository);
		ObjectNode result = upstream == null || upstream.search() == null ? null : this.upstreamQuery(upstream.remote(), upstream.search(), search, null);
		if (result == null) {
			return null;
		}
		ArrayNode data = Json.array();
		int removed = 0;
		for (JsonNode hit : result.path("data")) {
			String id = Json.text(hit, "id");
			if (id != null && access.allows(AccessLevel.READ, id.toLowerCase(Locale.ROOT))) {
				data.add(hit);
			} else {
				removed++;
			}
		}
		rewrite(data, prefixes(upstream, base, search.semVer2()));
		ObjectNode root = Json.object();
		root.put("totalHits", Math.max(data.size(), result.path("totalHits").asInt(data.size()) - removed));
		root.set("data", data);
		return root;
	}
	
	/**
	 * Searches all members of a virtual feed the caller may read and merges the results in the order of the members, a package found in several members
	 * is listed once with the result of the first.<br>
	 */
	@NonNull
	private ObjectNode virtualSearch(@NonNull RepositoryEntity repository, @NonNull RepositoryAccess access, @NonNull SearchQuery search, @NonNull String base) throws Exception {
		SearchQuery all = search.firstPages();
		Map<String, JsonNode> hits = new LinkedHashMap<>();
		int totalHits = 0;
		for (RepositoryAccess member : this.members(repository, access.principal())) {
			ObjectNode result = this.classOf(member.repository()) == RepositoryClass.LOCAL ? this.localSearch(member.repository(), member, all, base) : this.remoteSearch(member.repository(), member, all, base);
			if (result == null) {
				continue;
			}
			totalHits += result.path("totalHits").asInt(0);
			for (JsonNode hit : result.path("data")) {
				String id = Json.text(hit, "id", "").toLowerCase(Locale.ROOT);
				if (!access.allows(AccessLevel.READ, id) || hits.putIfAbsent(id, hit) != null) {
					totalHits--;
				}
			}
		}
		ObjectNode root = Json.object();
		root.put("totalHits", Math.max(totalHits, hits.size()));
		ArrayNode data = root.putArray("data");
		hits.values().stream().skip(search.skip()).limit(search.take()).forEach(data::add);
		return root;
	}
	
	/**
	 * Passes an autocomplete to the upstream of a remote feed, the package ids the caller may not read are removed from the result.<br>
	 */
	@Nullable
	private ObjectNode remoteAutocomplete(@NonNull RepositoryEntity repository, @NonNull RepositoryAccess access, @NonNull SearchQuery search, @Nullable String lowerId) throws Exception {
		Upstream upstream = this.upstream(repository);
		ObjectNode result = upstream == null || upstream.autocomplete() == null ? null : this.upstreamQuery(upstream.remote(), upstream.autocomplete(), search, lowerId);
		if (result == null) {
			return null;
		}
		ArrayNode data = Json.array();
		int removed = 0;
		for (JsonNode entry : result.path("data")) {
			if (entry.isString() && (lowerId != null || access.allows(AccessLevel.READ, entry.asString().toLowerCase(Locale.ROOT)))) {
				data.add(entry);
			} else {
				removed++;
			}
		}
		ObjectNode root = Json.object();
		root.put("totalHits", Math.max(data.size(), result.path("totalHits").asInt(data.size()) - removed));
		root.set("data", data);
		return root;
	}
	
	/**
	 * Merges the autocomplete of all members of a virtual feed the caller may read: the package ids in the order of the members, or the versions of a package.<br>
	 */
	@NonNull
	private ObjectNode virtualAutocomplete(@NonNull RepositoryEntity repository, @NonNull RepositoryAccess access, @NonNull SearchQuery search, @Nullable String lowerId) throws Exception {
		SearchQuery all = search.firstPages();
		Map<String, String> entries = new LinkedHashMap<>();
		List<RepositoryAccess> members = lowerId == null ? this.members(repository, access.principal()) : this.members(repository, access.principal(), lowerId);
		for (RepositoryAccess member : members) {
			ObjectNode result = this.classOf(member.repository()) == RepositoryClass.LOCAL ? this.localAutocomplete(member.repository(), member, all, lowerId) : this.remoteAutocomplete(member.repository(), member, all, lowerId);
			if (result == null) {
				continue;
			}
			for (JsonNode entry : result.path("data")) {
				String value = entry.asString();
				if (lowerId != null || access.allows(AccessLevel.READ, value.toLowerCase(Locale.ROOT))) {
					entries.putIfAbsent(lowerId == null ? value.toLowerCase(Locale.ROOT) : versionKey(value), value);
				}
			}
		}
		ObjectNode root = Json.object();
		ArrayNode data = root.putArray("data");
		if (lowerId != null) {
			entries.values().stream().sorted(Versions.SEMVER).forEach(data::add);
		} else {
			entries.values().stream().skip(search.skip()).limit(search.take()).forEach(data::add);
		}
		root.put("totalHits", entries.size());
		return root;
	}
	
	/**
	 * The resources of the service index of an upstream, the base urls end with a slash.<br>
	 */
	private record Upstream(@NonNull RemoteConfigEntity remote, @Nullable String flat, @Nullable String registrations, @Nullable String registrationsSemVer2, @Nullable String search, @Nullable String autocomplete) {}
	
	/**
	 * The parameters of a search or an autocomplete.<br>
	 *
	 * @param query The search text in lower case
	 * @param packageType The package type to search for, null for all
	 */
	private record SearchQuery(@NonNull String query, int skip, int take, boolean prerelease, boolean semVer2, @Nullable String packageType) {
		
		@NonNull
		private static SearchQuery of(@NonNull Context ctx) {
			String packageType = ctx.queryParam("packageType");
			return new SearchQuery(Objects.requireNonNullElse(ctx.queryParam("q"), "").toLowerCase(Locale.ROOT).strip(), parseInt(ctx.queryParam("skip"), 0), Math.min(parseInt(ctx.queryParam("take"), 20), MAX_TAKE),
				Boolean.parseBoolean(ctx.queryParam("prerelease")), includesSemVer2(ctx), packageType == null || packageType.isBlank() ? null : packageType.strip());
		}
		
		/**
		 * The query for the results up to the end of the requested page, each member of a virtual feed is asked for them before the merged result is paged.<br>
		 */
		@NonNull
		private SearchQuery firstPages() {
			return new SearchQuery(this.query, 0, Math.min(this.skip + this.take, MAX_TAKE), this.prerelease, this.semVer2, this.packageType);
		}
	}
	//endregion
	
	private void push(@NonNull Context ctx, @NonNull RepositoryEntity repository) throws Exception {
		RepositoryAccess access = this.authorizeAny(ctx, repository, AccessLevel.WRITE);
		
		StoredBlob blob;
		if (ctx.isMultipartFormData()) {
			List<UploadedFile> files = ctx.uploadedFiles();
			if (files.isEmpty()) {
				throw HttpError.badRequest("Missing package file");
			}
			try (InputStream input = files.getFirst().content()) {
				blob = this.services.artifacts().upload(input);
			}
		} else {
			try (InputStream input = ctx.bodyInputStream()) {
				blob = this.services.artifacts().upload(input);
			}
		}
		this.push(access, blob, false);
		ctx.status(201);
	}
	
	/**
	 * Publishes a pushed package, its id and version are read from its nuspec. The blob is released if the package is rejected.<br>
	 *
	 * @param identicalIsUnchanged Whether pushing the identical package again succeeds without a change, the web ui retries uploads this way,
	 * while {@code dotnet nuget push} expects a conflict for an existing version
	 */
	private Upload.@NonNull Result push(@NonNull RepositoryAccess access, @NonNull StoredBlob blob, boolean identicalIsUnchanged) throws Exception {
		RepositoryEntity repository = access.repository();
		Principal principal = access.principal();
		Nuspec nuspec;
		try {
			nuspec = this.services.artifacts().blobStore().withLocalFile(blob.sha256(), path -> readNuspec(path.toFile()));
		} catch (HttpError e) {
			// An unreachable storage location answers 503, the package itself may be valid
			throw e;
		} catch (Exception e) {
			this.services.artifacts().releaseBlobs(List.of(PathRepositoryHandler.fakeFile(repository, blob)));
			throw HttpError.badRequest("Invalid package: " + e.getMessage());
		}
		
		String lowerId = nuspec.id().toLowerCase(Locale.ROOT);
		// The id is only known from the package, so a push of a package the caller may not publish is rejected after the upload
		if (!access.allows(AccessLevel.WRITE, lowerId)) {
			this.services.artifacts().releaseBlobs(List.of(PathRepositoryHandler.fakeFile(repository, blob)));
			throw access.forbidden(AccessLevel.WRITE, lowerId);
		}
		String version = normalize(nuspec.version());
		String lowerVersion = version.toLowerCase(Locale.ROOT);
		ObjectNode metadata = nuspec.metadata();
		metadata.put("version", version);
		metadata.put("listed", true);
		String path = lowerId + "/" + lowerVersion + "/" + lowerId + "." + lowerVersion + ".nupkg";
		
		boolean created;
		try {
			created = this.services.artifacts().transaction(work -> {
				if (this.services.packages().get(work, repository.name(), lowerId, lowerVersion) != null) {
					FileEntity existing = this.services.artifacts().get(work, repository.name(), path);
					if (identicalIsUnchanged && existing != null && existing.sha256().equals(blob.sha256())) {
						return false;
					}
					if (!repository.allowRedeploy()) {
						throw HttpError.conflict("Version " + version + " already exists; releases are immutable");
					}
					this.services.packages().delete(work, repository.name(), lowerId, lowerVersion);
				}
				this.services.artifacts().put(work, repository.name(), path, blob, "application/octet-stream", lowerId, lowerVersion, null, username(principal));
				this.services.packages().create(work, repository.name(), lowerId, lowerVersion, Json.write(metadata), username(principal));
				return true;
			});
		} catch (HttpError | SqlException e) {
			this.services.artifacts().releaseBlobs(List.of(PathRepositoryHandler.fakeFile(repository, blob)));
			if (SqlErrors.isUniqueViolation(e)) {
				throw HttpError.conflict("Version " + version + " was pushed concurrently");
			}
			throw e;
		}
		return new Upload.Result(lowerId, lowerVersion, List.of(path), created);
	}
	
	/**
	 * Publishes a {@code .nupkg} of the web ui like {@code dotnet nuget push}, the id and the version are read from its nuspec.<br>
	 */
	@Override
	public Upload.@NonNull Result upload(@NonNull Upload upload) throws Exception {
		Upload.Part file = upload.requireFile("file");
		if (!file.fileName().toLowerCase(Locale.ROOT).endsWith(".nupkg")) {
			throw HttpError.badRequest(file.fileName() + " is not a NuGet package (.nupkg)");
		}
		return this.push(upload.access(), file.blob(), true);
	}
	
	private void setListed(@NonNull Context ctx, @NonNull RepositoryEntity repository, @NonNull String id, @NonNull String version, boolean listed) throws Exception {
		String lowerId = id.toLowerCase(Locale.ROOT);
		this.authorize(ctx, repository, AccessLevel.WRITE, lowerId);
		String lowerVersion = normalize(version).toLowerCase(Locale.ROOT);
		PackageVersionEntity entity = this.services.packages().get(repository.name(), lowerId, lowerVersion);
		if (entity == null) {
			throw HttpError.notFound();
		}
		ObjectNode metadata = Json.parseObject(entity.metadata());
		metadata.put("listed", listed);
		this.services.packages().setYanked(repository.name(), lowerId, lowerVersion, !listed, Json.write(metadata));
		ctx.status(listed ? 200 : 204);
	}
	
	private record Nuspec(@NonNull String id, @NonNull String version, @NonNull ObjectNode metadata) {}
}
