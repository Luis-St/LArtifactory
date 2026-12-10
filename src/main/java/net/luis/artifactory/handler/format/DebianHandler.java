package net.luis.artifactory.handler.format;

import io.javalin.http.Context;
import net.luis.artifactory.Services;
import net.luis.artifactory.auth.AccessLevel;
import net.luis.artifactory.auth.Principal;
import net.luis.artifactory.auth.RepositoryAccess;
import net.luis.artifactory.database.SqlErrors;
import net.luis.artifactory.database.UnitOfWork;
import net.luis.artifactory.database.entity.FileEntity;
import net.luis.artifactory.database.entity.RemoteConfigEntity;
import net.luis.artifactory.database.entity.RepositoryEntity;
import net.luis.artifactory.handler.format.DebianPackage.Control;
import net.luis.artifactory.handler.format.DebianPackage.InvalidPackageException;
import net.luis.artifactory.http.HttpError;
import net.luis.artifactory.http.Requests;
import net.luis.artifactory.repository.DebianSigningKey;
import net.luis.artifactory.repository.RepositoryClass;
import net.luis.artifactory.repository.RepositoryType;
import net.luis.artifactory.storage.StoredBlob;
import net.luis.artifactory.util.Json;
import net.luis.artifactory.repository.ArtifactService.FileState;
import net.luis.utils.io.database.exception.SqlException;
import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;
import org.jspecify.annotations.NonNull;
import org.jspecify.annotations.Nullable;
import tools.jackson.databind.node.ObjectNode;

import java.io.*;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.*;
import java.time.format.DateTimeFormatter;
import java.time.format.DateTimeParseException;
import java.util.*;
import java.util.concurrent.ConcurrentHashMap;
import java.util.regex.Pattern;
import java.util.zip.GZIPOutputStream;

/**
 * Debian (APT) repository of binary packages.<br>
 * <ul>
 *     <li>Upload: {@code PUT {base}/debian/{repo}/pool/{distribution}/{component}/{file}.deb}</li>
 *     <li>Source list: {@code deb {base}/debian/{repo} {distribution} {component}}</li>
 *     <li>Signing key: {@code {base}/debian/{repo}/public.key}</li>
 * </ul>
 * <p>
 *     Packages are stored at {@code pool/{distribution}/{component}/{initial}/{package}/{package}_{version}_{architecture}.deb}.
 *     The indexes below {@code dists/} are generated from the stored packages and kept in memory,
 *     they are regenerated whenever the packages of a distribution changed, no matter which api changed them.
 * </p>
 * <p>
 *     A remote repository proxies an upstream apt repository (see {@link DebianRemote}). A virtual repository generates its indexes from the indexes
 *     of its members, the first member wins per package, version and architecture, and signs them with the key of this server like a local repository.
 * </p>
 */
public class DebianHandler extends FormatHandler {
	
	private static final Logger LOGGER = LogManager.getLogger(DebianHandler.class);
	/**
	 * Number of earlier index generations whose {@code Packages} files stay reachable by hash.<br>
	 */
	private static final int BY_HASH_GENERATIONS = 10;
	/**
	 * The indexes of a virtual repository can contain a whole upstream distribution, fewer generations of them are kept in memory.<br>
	 */
	private static final int VIRTUAL_BY_HASH_GENERATIONS = 2;
	private static final int MAX_VERSION_LENGTH = 128;
	public static final String CONTENT_TYPE = "application/vnd.debian.binary-package";
	private static final Pattern NAME = Pattern.compile("[A-Za-z0-9][A-Za-z0-9._-]{0,63}");
	private static final Pattern PACKAGE = Pattern.compile("[a-z0-9][a-z0-9+.-]{1,127}");
	private static final Pattern VERSION = Pattern.compile("(?:[0-9]{1,9}:)?[0-9A-Za-z][A-Za-z0-9.+~-]*");
	private static final Pattern ARCHITECTURE = Pattern.compile("[a-z0-9][a-z0-9-]{0,31}");
	/**
	 * Fields of a {@code Packages} entry that describe the stored file, a control file can not set them.<br>
	 */
	private static final Set<String> FILE_FIELDS = Set.of("Filename", "Size", "MD5sum", "SHA1", "SHA256", "SHA512");
	private static final DateTimeFormatter RELEASE_DATE = DateTimeFormatter.ofPattern("EEE, dd MMM yyyy HH:mm:ss 'UTC'", Locale.ROOT).withZone(ZoneOffset.UTC);
	private final Map<String, Snapshot> snapshots = new ConcurrentHashMap<>();
	private final Map<String, Object> locks = new ConcurrentHashMap<>();
	/**
	 * Serializes the uploads, deletes and promotions of a repository, shared by every handler instance and the version retention job.<br>
	 */
	private static final Map<String, Object> REPOSITORY_LOCKS = new ConcurrentHashMap<>();
	private volatile DebianSigningKey signingKey;
	private final DebianRemote remote;
	
	public DebianHandler(@NonNull Services services) {
		super(services);
		// An existing key is loaded at startup, so a wrong passphrase or a broken key stops the start instead of failing every index request
		this.signingKey = DebianSigningKey.loadExisting(services.config().debianSigningKey(), services.config().debianSigningPassphrase(), services.config().storagePath());
		this.remote = new DebianRemote(services, this.remoteContent, this::signingKey);
	}
	
	/**
	 * The monitor that serializes the uploads, deletes and promotions of a Debian repository, a deletion of the version retention job holds it as well,
	 * so an upload can not add a file to a version while the version is deleted.<br>
	 */
	@NonNull
	public static Object repositoryLock(@NonNull String repository) {
		return REPOSITORY_LOCKS.computeIfAbsent(repository, _ -> new Object());
	}
	
	/**
	 * Returns the path a package is stored at, the epoch is not part of the file name as in the Debian archive.<br>
	 */
	@NonNull
	public static String poolPath(@NonNull String distribution, @NonNull String component, @NonNull String packageName, @NonNull String version, @NonNull String architecture) {
		String initial = packageName.startsWith("lib") && packageName.length() > 3 ? packageName.substring(0, 4) : packageName.substring(0, 1);
		int colon = version.indexOf(':');
		String fileVersion = colon < 0 ? version : version.substring(colon + 1);
		return "pool/" + distribution + "/" + component + "/" + initial + "/" + packageName + "/" + packageName + "_" + fileVersion + "_" + architecture + ".deb";
	}
	
	/**
	 * Builds the {@code Packages} entry of a stored package.<br>
	 */
	@NonNull
	static String packagesEntry(@NonNull String control, @NonNull FileEntity file) throws InvalidPackageException {
		Control parsed = Control.parse(control);
		parsed.requireUniqueFields();
		StringBuilder entry = new StringBuilder(parsed.textWithout(FILE_FIELDS));
		entry.append("Filename: ").append(file.path()).append('\n');
		entry.append("Size: ").append(file.size()).append('\n');
		entry.append("MD5sum: ").append(file.md5()).append('\n');
		entry.append("SHA1: ").append(file.sha1()).append('\n');
		entry.append("SHA256: ").append(file.sha256()).append('\n');
		if (file.sha512() != null) {
			entry.append("SHA512: ").append(file.sha512()).append('\n');
		}
		return entry.toString();
	}
	
	/**
	 * Returns the metadata of a package file: its distribution (if it is part of the pool path), component, architecture and control file.<br>
	 */
	@NonNull
	static String fileMetadata(@Nullable String distribution, @NonNull String component, @NonNull String architecture, @NonNull Control control) {
		ObjectNode metadata = Json.object();
		if (distribution != null) {
			metadata.put("distribution", distribution);
		}
		metadata.put("component", component);
		metadata.put("architecture", architecture);
		metadata.put("control", control.text());
		return Json.write(metadata);
	}
	
	/**
	 * Returns the metadata of a package version from its control file: the first line of the description, the maintainer, the section and the homepage.<br>
	 */
	@NonNull
	static String versionMetadata(@NonNull Control control) {
		ObjectNode metadata = Json.object();
		String description = control.get("Description");
		if (description != null) {
			metadata.put("description", description.lines().findFirst().orElse("").strip());
		}
		for (String field : List.of("Maintainer", "Section", "Homepage")) {
			String value = control.get(field);
			if (value != null) {
				metadata.put(field.toLowerCase(Locale.ROOT), value);
			}
		}
		return Json.write(metadata);
	}
	
	@NonNull
	private static String hex(@NonNull String algorithm, byte @NonNull [] data) {
		try {
			return HexFormat.of().formatHex(MessageDigest.getInstance(algorithm).digest(data));
		} catch (NoSuchAlgorithmException e) {
			throw new IllegalStateException(e);
		}
	}
	
	private static byte @NonNull [] gzip(byte @NonNull [] data) {
		try {
			ByteArrayOutputStream output = new ByteArrayOutputStream();
			// The gzip header of the jdk has no modification time, so equal indexes compress to equal bytes
			try (GZIPOutputStream gzip = new GZIPOutputStream(output)) {
				gzip.write(data);
			}
			return output.toByteArray();
		} catch (IOException e) {
			throw new UncheckedIOException(e);
		}
	}
	
	@NonNull
	private static String requireName(@NonNull String kind, @NonNull String value) {
		if (!NAME.matcher(value).matches()) {
			throw HttpError.badRequest("Invalid " + kind + ": " + value);
		}
		return value;
	}
	
	@NonNull
	private static String required(@NonNull Control control, @NonNull String field, @NonNull Pattern pattern) throws InvalidPackageException {
		String value = control.get(field);
		if (value == null || value.isBlank()) {
			throw new InvalidPackageException("Control file has no " + field + " field");
		}
		if (value.length() > MAX_VERSION_LENGTH || !pattern.matcher(value).matches()) {
			throw new InvalidPackageException("Invalid " + field + " in control file: " + value);
		}
		return value;
	}
	
	@Override
	@NonNull
	public RepositoryType type() {
		return RepositoryType.DEBIAN;
	}
	
	@Override
	public void handle(@NonNull Context ctx, @NonNull RepositoryEntity repository, @NonNull String rawPath) throws Exception {
		List<String> segments = Requests.decodedSegments(rawPath);
		String method = Requests.method(ctx);
		boolean pool = !segments.isEmpty() && "pool".equals(segments.getFirst());
		RepositoryClass kind = this.classOf(repository);
		
		if (kind != RepositoryClass.LOCAL && !"GET".equals(method) && !"HEAD".equals(method)) {
			this.authorizeAny(ctx, repository, AccessLevel.READ);
			throw readOnly();
		}
		if (("PUT".equals(method) || "POST".equals(method)) && pool && segments.size() >= 4) {
			this.upload(ctx, repository, segments);
			return;
		}
		if ("DELETE".equals(method) && pool) {
			this.delete(ctx, repository, String.join("/", segments));
			return;
		}
		if (!"GET".equals(method) && !"HEAD".equals(method)) {
			throw HttpError.methodNotAllowed();
		}
		RepositoryAccess access = this.authorizeAny(ctx, repository, AccessLevel.READ);
		
		if (segments.equals(List.of("public.key"))) {
			byte[] key = this.signingKey().armoredPublicKey().getBytes(StandardCharsets.US_ASCII);
			serveBytes(ctx, key, "application/pgp-keys", null);
		} else if (pool) {
			if (!this.servePool(ctx, access, kind, String.join("/", segments))) {
				throw HttpError.notFound();
			}
		} else if (segments.size() >= 3 && "dists".equals(segments.getFirst())) {
			// The signed indexes list every package of a distribution, they are shared by all callers and served by hash,
			// so a caller restricted to some packages can not read them, it downloads its packages from the pool directly
			if (!access.allows(AccessLevel.READ)) {
				throw HttpError.forbidden("The indexes of repository " + repository.name() + " require read access to the whole repository");
			}
			String distribution = segments.get(1);
			List<String> rest = segments.subList(2, segments.size());
			if (!NAME.matcher(distribution).matches()) {
				throw HttpError.notFound();
			}
			switch (kind) {
				case LOCAL -> this.index(ctx, repository, distribution, rest);
				case REMOTE -> this.remote.serveIndex(ctx, repository, distribution, rest);
				case VIRTUAL -> this.virtualIndex(ctx, access, distribution, rest);
			}
		} else {
			throw HttpError.notFound();
		}
	}
	
	@NonNull
	private DebianSigningKey signingKey() {
		DebianSigningKey key = this.signingKey;
		if (key == null) {
			synchronized (this) {
				key = this.signingKey;
				if (key == null) {
					key = DebianSigningKey.load(this.services.config().debianSigningKey(), this.services.config().debianSigningPassphrase(), this.services.config().storagePath());
					this.signingKey = key;
				}
			}
		}
		return key;
	}
	
	/**
	 * Serves a file of the pool: the stored package of a local repository, the cached or upstream file of a remote repository,
	 * or the file of the first member of a virtual repository that has it and allows the caller to read its package.<br>
	 *
	 * @return true if the request was served
	 */
	private boolean servePool(@NonNull Context ctx, @NonNull RepositoryAccess access, @NonNull RepositoryClass kind, @NonNull String path) throws Exception {
		switch (kind) {
			case LOCAL -> {
				FileEntity file = this.services.artifacts().get(access.repository().name(), path);
				if (file == null || !access.allows(AccessLevel.READ, file.packageName())) {
					return false;
				}
				this.services.artifacts().serve(ctx, file, CONTENT_TYPE);
				return true;
			}
			case REMOTE -> {
				return this.remote.servePool(ctx, access, path);
			}
			case VIRTUAL -> {
				if (!access.allows(AccessLevel.READ, DebianRemote.packageName(path))) {
					return false;
				}
				for (RepositoryAccess member : this.members(access.repository(), access.principal())) {
					if (this.servePool(ctx, member, this.classOf(member.repository()), path)) {
						return true;
					}
				}
				return false;
			}
		}
		return false;
	}
	
	private void index(@NonNull Context ctx, @NonNull RepositoryEntity repository, @NonNull String distribution, @NonNull List<String> rest) throws Exception {
		Snapshot snapshot = this.snapshot(repository, distribution);
		if (snapshot == null) {
			throw HttpError.notFound("No such distribution: " + distribution);
		}
		serveSnapshot(ctx, snapshot, rest);
	}
	
	/**
	 * Serves a file of generated indexes, a {@code Packages} file of an earlier generation is still served by hash.<br>
	 */
	private static void serveSnapshot(@NonNull Context ctx, @NonNull Snapshot snapshot, @NonNull List<String> rest) {
		String path = String.join("/", rest);
		byte[] content = snapshot.files().get(path);
		// Clients that support Acquire-By-Hash fetch {component}/binary-{arch}/by-hash/{algorithm}/{digest},
		// the previous generation is kept so a client that fetched the old InRelease still finds its indexes
		if (content == null && rest.size() == 5 && "by-hash".equals(rest.get(2))) {
			String key = rest.get(0) + "/" + rest.get(1) + "/" + rest.get(3) + "/" + rest.get(4);
			for (Map<String, byte[]> generation : snapshot.byHash()) {
				content = generation.get(key);
				if (content != null) {
					break;
				}
			}
		}
		if (content == null) {
			throw HttpError.notFound();
		}
		String name = rest.getLast();
		String contentType = name.endsWith(".gz") ? "application/gzip" : "Release.gpg".equals(name) ? "application/pgp-signature" : "text/plain; charset=utf-8";
		ctx.header("Cache-Control", "no-cache");
		serveBytes(ctx, content, contentType, snapshot.date());
	}
	
	static void serveBytes(@NonNull Context ctx, byte @NonNull [] content, @NonNull String contentType, @Nullable Instant lastModified) {
		String etag = "\"" + hex("SHA-256", content) + "\"";
		ctx.header("ETag", etag);
		if (lastModified != null) {
			ctx.header("Last-Modified", Requests.httpDate(lastModified));
		}
		String ifNoneMatch = ctx.header("If-None-Match");
		boolean etagMatches = ifNoneMatch != null && Arrays.stream(ifNoneMatch.split(",")).map(String::strip).anyMatch(value -> value.equals(etag) || value.equals("W/" + etag) || "*".equals(value));
		if (etagMatches || (lastModified != null && ifNoneMatch == null && notModifiedSince(ctx.header("If-Modified-Since"), lastModified))) {
			ctx.status(304);
			return;
		}
		ctx.status(200).contentType(contentType);
		ctx.header("Content-Length", String.valueOf(content.length));
		if (!Requests.isHead(ctx)) {
			ctx.result(content);
		}
	}
	
	private static boolean notModifiedSince(@Nullable String header, @NonNull Instant lastModified) {
		if (header == null) {
			return false;
		}
		try {
			Instant since = ZonedDateTime.parse(header.strip(), DateTimeFormatter.RFC_1123_DATE_TIME).toInstant();
			return !lastModified.truncatedTo(java.time.temporal.ChronoUnit.SECONDS).isAfter(since);
		} catch (DateTimeParseException e) {
			return false;
		}
	}
	
	@NonNull
	private static String fingerprint(@NonNull List<FileState> states) {
		StringBuilder state = new StringBuilder();
		for (FileState file : states) {
			state.append(file.path()).append('\0').append(file.sha256()).append('\0').append(file.createdAt().toEpochMilli()).append('\n');
		}
		return hex("SHA-256", state.toString().getBytes(StandardCharsets.UTF_8));
	}
	
	/**
	 * Returns the indexes of a distribution, regenerated if its packages changed since they were generated.<br>
	 * The check reads only path, digest and creation time of the packages, the metadata is loaded only to regenerate.<br>
	 *
	 * @return The indexes, null if the distribution holds no packages
	 */
	@Nullable
	private Snapshot snapshot(@NonNull RepositoryEntity repository, @NonNull String distribution) throws Exception {
		String prefix = "pool/" + distribution + "/";
		String key = repository.name() + "\0" + distribution;
		List<FileState> states = this.services.artifacts().states(repository.name(), prefix);
		if (states.isEmpty()) {
			this.snapshots.remove(key);
			this.locks.remove(key);
			return null;
		}
		Snapshot current = this.snapshots.get(key);
		if (current != null && current.fingerprint().equals(fingerprint(states))) {
			return current;
		}
		synchronized (this.locks.computeIfAbsent(key, _ -> new Object())) {
			// Read again inside the lock, so a request that saw an older state can not replace newer indexes with older ones
			List<FileEntity> files = this.services.artifacts().list(repository.name(), prefix);
			if (files.isEmpty()) {
				this.snapshots.remove(key);
				return null;
			}
			String fingerprint = fingerprint(files.stream().map(file -> new FileState(file.path(), file.sha256(), file.createdAt())).toList());
			current = this.snapshots.get(key);
			if (current != null && current.fingerprint().equals(fingerprint)) {
				return current;
			}
			Snapshot generated = this.generate(repository, distribution, files, fingerprint, current);
			this.snapshots.put(key, generated);
			this.pruneDeletedRepositories();
			return generated;
		}
	}
	
	/**
	 * Returns the time of a new generation, in whole seconds and after the previous generation.<br>
	 * apt revalidates InRelease with If-Modified-Since and ignores a Release whose Date is not newer than the cached one,
	 * so every change has to move the date forward. It must not be ahead of the clock either, sqv rejects a signature
	 * created in the future, so a second change within one second waits for the next second instead.<br>
	 */
	@NonNull
	static Instant generationDate(@Nullable Instant previous) {
		Instant date = Instant.now().truncatedTo(java.time.temporal.ChronoUnit.SECONDS);
		if (previous == null || date.isAfter(previous)) {
			return date;
		}
		if (previous.isAfter(date.plusSeconds(1))) {
			// The clock went back, waiting for it would block for as long as it jumped
			return previous.plusSeconds(1);
		}
		Instant next = previous.plusSeconds(1);
		try {
			Thread.sleep(Math.max(1, Duration.between(Instant.now(), next).toMillis() + 1));
		} catch (InterruptedException e) {
			Thread.currentThread().interrupt();
		}
		return next;
	}
	
	/**
	 * Drops the indexes of repositories that were deleted, requests to them never reach this handler again.<br>
	 */
	private void pruneDeletedRepositories() throws SqlException {
		Set<String> names = new HashSet<>();
		for (String key : this.snapshots.keySet()) {
			names.add(key.substring(0, key.indexOf('\0')));
		}
		for (String name : names) {
			if (this.services.repositories().get(name) == null) {
				this.snapshots.keySet().removeIf(key -> key.startsWith(name + "\0"));
				this.locks.keySet().removeIf(key -> key.startsWith(name + "\0"));
				REPOSITORY_LOCKS.remove(name);
			}
		}
	}
	
	@NonNull
	private Snapshot generate(@NonNull RepositoryEntity repository, @NonNull String distribution, @NonNull List<FileEntity> files, @NonNull String fingerprint, @Nullable Snapshot previous) {
		// component -> architecture -> entries sorted by package, version and architecture
		Map<String, Map<String, SortedMap<String, String>>> entries = new TreeMap<>();
		Map<String, SortedMap<String, String>> independent = new TreeMap<>();
		// Every configured architecture gets an index, so a client of an architecture without own packages still finds the
		// architecture independent ones, apt ignores a repository whose Release does not list the architecture of the client
		SortedSet<String> architectures = new TreeSet<>(this.services.config().debianArchitectures());
		architectures.add("all");
		for (FileEntity file : files) {
			ObjectNode metadata = Json.parseObject(file.metadata());
			String component = Json.text(metadata, "component");
			String architecture = Json.text(metadata, "architecture");
			String control = Json.text(metadata, "control");
			if (component == null || architecture == null || control == null) {
				continue;
			}
			String sortKey = file.packageName() + "\0" + file.version() + "\0" + architecture + "\0" + file.path();
			String entry;
			try {
				entry = packagesEntry(control, file);
			} catch (InvalidPackageException e) {
				LOGGER.warn("Skipping {} of repository {} in the Debian index: {}", file.path(), repository.name(), e.getMessage());
				continue;
			}
			entries.computeIfAbsent(component, _ -> new TreeMap<>());
			if ("all".equals(architecture)) {
				independent.computeIfAbsent(component, _ -> new TreeMap<>()).put(sortKey, entry);
			} else {
				architectures.add(architecture);
				entries.get(component).computeIfAbsent(architecture, _ -> new TreeMap<>()).put(sortKey, entry);
			}
		}
		Map<String, Map<String, List<String>>> packages = new TreeMap<>();
		for (String component : entries.keySet()) {
			for (String architecture : architectures) {
				// Architecture independent packages are listed in binary-all and in every binary-{arch} (No-Support-for-Architecture-all)
				SortedMap<String, String> listed = new TreeMap<>(independent.getOrDefault(component, Collections.emptySortedMap()));
				if (!"all".equals(architecture)) {
					listed.putAll(entries.get(component).getOrDefault(architecture, Collections.emptySortedMap()));
				}
				packages.computeIfAbsent(component, _ -> new TreeMap<>()).put(architecture, List.copyOf(listed.values()));
			}
		}
		return this.build(repository.name(), distribution, packages, architectures, fingerprint, previous, BY_HASH_GENERATIONS);
	}
	
	/**
	 * Generates the signed indexes of a distribution from its {@code Packages} entries.<br>
	 *
	 * @param origin The origin and label of the {@code Release}, the name of the repository
	 * @param packages The entries of each {@code Packages} file by component and architecture, each entry ends with a line break
	 * @param generations The number of earlier generations whose indexes stay reachable by hash
	 */
	@NonNull
	private Snapshot build(@NonNull String origin, @NonNull String distribution, @NonNull Map<String, Map<String, List<String>>> packages, @NonNull SortedSet<String> architectures,
						   @NonNull String fingerprint, @Nullable Snapshot previous, int generations) {
		Instant date = generationDate(previous == null ? null : previous.date());
		
		Map<String, byte[]> generated = new LinkedHashMap<>();
		Map<String, byte[]> byHash = new HashMap<>();
		for (Map.Entry<String, Map<String, List<String>>> component : packages.entrySet()) {
			for (Map.Entry<String, List<String>> architecture : component.getValue().entrySet()) {
				byte[] content = String.join("\n", architecture.getValue()).getBytes(StandardCharsets.UTF_8);
				String directory = component.getKey() + "/binary-" + architecture.getKey();
				for (Map.Entry<String, byte[]> index : Map.of("Packages", content, "Packages.gz", gzip(content)).entrySet()) {
					generated.put(directory + "/" + index.getKey(), index.getValue());
					byHash.put(directory + "/SHA256/" + hex("SHA-256", index.getValue()), index.getValue());
					byHash.put(directory + "/SHA512/" + hex("SHA-512", index.getValue()), index.getValue());
				}
			}
		}
		
		StringBuilder release = new StringBuilder();
		release.append("Origin: ").append(origin).append('\n');
		release.append("Label: ").append(origin).append('\n');
		release.append("Suite: ").append(distribution).append('\n');
		release.append("Codename: ").append(distribution).append('\n');
		release.append("Date: ").append(RELEASE_DATE.format(date)).append('\n');
		release.append("Architectures: ").append(String.join(" ", architectures)).append('\n');
		release.append("Components: ").append(String.join(" ", packages.keySet())).append('\n');
		release.append("Acquire-By-Hash: yes\n");
		release.append("No-Support-for-Architecture-all: Packages\n");
		for (Map.Entry<String, String> algorithm : List.of(Map.entry("SHA256", "SHA-256"), Map.entry("SHA512", "SHA-512"))) {
			release.append(algorithm.getKey()).append(":\n");
			for (Map.Entry<String, byte[]> index : new TreeMap<>(generated).entrySet()) {
				release.append(' ').append(hex(algorithm.getValue(), index.getValue())).append(' ').append(index.getValue().length).append(' ').append(index.getKey()).append('\n');
			}
		}
		String releaseText = release.toString();
		DebianSigningKey key = this.signingKey();
		generated.put("Release", releaseText.getBytes(StandardCharsets.UTF_8));
		generated.put("Release.gpg", key.detachedSignature(releaseText.getBytes(StandardCharsets.UTF_8), date).getBytes(StandardCharsets.US_ASCII));
		generated.put("InRelease", key.clearSign(releaseText, date).getBytes(StandardCharsets.UTF_8));
		List<Map<String, byte[]>> kept = new ArrayList<>();
		kept.add(Map.copyOf(byHash));
		if (previous != null) {
			kept.addAll(previous.byHash().subList(0, Math.min(previous.byHash().size(), generations)));
		}
		return new Snapshot(fingerprint, date, Map.copyOf(generated), List.copyOf(kept));
	}
	
	//region Virtual repositories
	
	/**
	 * Serves a file of the generated indexes of a distribution of a virtual repository.<br>
	 * The indexes merge the members the caller can read as a whole, a member the caller can only read in part is left out like the indexes of a local repository.
	 * They are kept per set of merged members and generated again once a member changed, which is checked by the fingerprint of a local member
	 * and the {@code Release} of a remote member, that is revalidated after the metadata time to live.<br>
	 */
	private void virtualIndex(@NonNull Context ctx, @NonNull RepositoryAccess access, @NonNull String distribution, @NonNull List<String> rest) throws Exception {
		RepositoryEntity repository = access.repository();
		List<MemberIndex> members = new ArrayList<>();
		StringBuilder state = new StringBuilder();
		for (RepositoryAccess member : this.members(repository, access.principal())) {
			if (!member.allows(AccessLevel.READ)) {
				continue;
			}
			MemberIndex index = this.memberIndex(member.repository(), distribution);
			if (index != null) {
				members.add(index);
				state.append(member.repository().name()).append('\0').append(index.state()).append('\n');
			}
		}
		if (members.isEmpty()) {
			throw HttpError.notFound("No such distribution: " + distribution);
		}
		String key = repository.name() + "\0" + distribution + "\0" + String.join(",", members.stream().map(member -> member.repository().name()).toList());
		String fingerprint = hex("SHA-256", state.toString().getBytes(StandardCharsets.UTF_8));
		Snapshot current = this.snapshots.get(key);
		if (current == null || !current.fingerprint().equals(fingerprint)) {
			synchronized (this.locks.computeIfAbsent(key, _ -> new Object())) {
				current = this.snapshots.get(key);
				if (current == null || !current.fingerprint().equals(fingerprint)) {
					current = this.merge(repository, distribution, members, fingerprint, current);
					this.snapshots.put(key, current);
					this.pruneDeletedRepositories();
				}
			}
		}
		serveSnapshot(ctx, current, rest);
	}
	
	/**
	 * Returns the indexes of a distribution of a member of a virtual repository, null if the member does not have the distribution.<br>
	 * A remote member whose {@code Release} does not verify against its upstream key is left out, the other members are still served.<br>
	 */
	@Nullable
	private MemberIndex memberIndex(@NonNull RepositoryEntity member, @NonNull String distribution) throws Exception {
		if (this.classOf(member) == RepositoryClass.LOCAL) {
			Snapshot snapshot = this.snapshot(member, distribution);
			if (snapshot == null) {
				return null;
			}
			DebianIndex.Release release = DebianIndex.parseRelease(new String(snapshot.files().get("Release"), StandardCharsets.UTF_8));
			return new MemberIndex(member, "local:" + snapshot.fingerprint(), release, snapshot, null, null);
		}
		RemoteConfigEntity remote = this.services.repositories().remoteConfig(member.name());
		if (remote == null) {
			return null;
		}
		try {
			DebianRemote.UpstreamRelease release = this.remote.release(member, remote, distribution);
			return release == null ? null : new MemberIndex(member, "remote:" + hex("SHA-256", release.text().getBytes(StandardCharsets.UTF_8)), release.index(), null, remote, release);
		} catch (HttpError e) {
			LOGGER.warn("Leaving member {} out of the indexes of {}: {}", member.name(), distribution, e.getMessage());
			return null;
		}
	}
	
	/**
	 * Merges the {@code Packages} entries of the members, the first member wins per package, version and architecture.<br>
	 * The architectures are those of {@code ARTIFACTORY_DEBIAN_ARCHITECTURES} and of the local members, an architecture only a remote member lists is left out,
	 * because a remote member can be a whole distribution of an upstream mirror and every architecture multiplies the size of the merged indexes.
	 * The architecture independent entries of each member are listed in every architecture, as in a local repository.<br>
	 */
	@NonNull
	private Snapshot merge(@NonNull RepositoryEntity repository, @NonNull String distribution, @NonNull List<MemberIndex> members, @NonNull String fingerprint, @Nullable Snapshot previous) throws Exception {
		SortedSet<String> architectures = new TreeSet<>(this.services.config().debianArchitectures());
		architectures.add("all");
		SortedSet<String> components = new TreeSet<>();
		for (MemberIndex member : members) {
			if (member.snapshot() != null) {
				architectures.addAll(member.release().architectures());
			}
			components.addAll(member.release().components());
		}
		Map<String, Map<String, LinkedHashMap<String, String>>> merged = new TreeMap<>();
		for (MemberIndex member : members) {
			for (String component : components) {
				if (!member.release().components().contains(component)) {
					continue;
				}
				List<String> independent = this.memberPackages(member, distribution, component, "all");
				for (String architecture : architectures) {
					LinkedHashMap<String, String> target = merged.computeIfAbsent(component, _ -> new TreeMap<>()).computeIfAbsent(architecture, _ -> new LinkedHashMap<>());
					List<String> entries = new ArrayList<>("all".equals(architecture) ? List.of() : this.memberPackages(member, distribution, component, architecture));
					entries.addAll(independent);
					for (String entry : entries) {
						String name = DebianIndex.field(entry, "Package");
						String version = DebianIndex.field(entry, "Version");
						String entryArchitecture = DebianIndex.field(entry, "Architecture");
						if (name != null && version != null && entryArchitecture != null) {
							target.putIfAbsent(name + "\0" + version + "\0" + entryArchitecture, entry);
						}
					}
				}
			}
		}
		Map<String, Map<String, List<String>>> packages = new TreeMap<>();
		for (String component : components) {
			for (String architecture : architectures) {
				LinkedHashMap<String, String> entries = merged.getOrDefault(component, Map.of()).getOrDefault(architecture, new LinkedHashMap<>());
				// Sorted like the indexes of a local repository, so the merged index does not change with the order the members list their entries in
				packages.computeIfAbsent(component, _ -> new TreeMap<>()).put(architecture, new TreeMap<>(entries).values().stream().toList());
			}
		}
		return this.build(repository.name(), distribution, packages, architectures, fingerprint, previous, VIRTUAL_BY_HASH_GENERATIONS);
	}
	
	/**
	 * Returns the {@code Packages} entries of a component and an architecture of a member, empty if the member has no such index.<br>
	 */
	@NonNull
	private List<String> memberPackages(@NonNull MemberIndex member, @NonNull String distribution, @NonNull String component, @NonNull String architecture) throws Exception {
		List<String> entries = new ArrayList<>();
		if (member.snapshot() != null) {
			byte[] content = member.snapshot().files().get(component + "/binary-" + architecture + "/Packages");
			if (content != null) {
				DebianIndex.paragraphs(new ByteArrayInputStream(content), entries::add);
			}
		} else {
			this.remote.packages(member.repository(), Objects.requireNonNull(member.remote()), distribution, Objects.requireNonNull(member.upstream()), component, architecture, entries::add);
		}
		return entries;
	}
	
	/**
	 * The indexes of a distribution of a member of a virtual repository.<br>
	 *
	 * @param state Changes whenever the indexes of the member change
	 * @param snapshot The generated indexes of a local member
	 * @param remote The upstream configuration of a remote member
	 * @param upstream The upstream release of a remote member
	 */
	private record MemberIndex(@NonNull RepositoryEntity repository, @NonNull String state, DebianIndex.@NonNull Release release, @Nullable Snapshot snapshot,
							   @Nullable RemoteConfigEntity remote, DebianRemote.@Nullable UpstreamRelease upstream) {}
	//endregion
	
	private void upload(@NonNull Context ctx, @NonNull RepositoryEntity repository, @NonNull List<String> segments) throws Exception {
		RepositoryAccess access = this.authorizeAny(ctx, repository, AccessLevel.WRITE);
		String distribution = requireName("distribution", segments.get(1));
		String component = requireName("component", segments.get(2));
		
		StoredBlob blob;
		try (InputStream input = ctx.bodyInputStream()) {
			blob = this.services.artifacts().upload(input);
		}
		Published published = this.publish(access, distribution, component, blob);
		ObjectNode response = Json.object();
		response.put("path", published.path());
		response.put("package", published.packageName());
		response.put("version", published.version());
		response.put("architecture", published.architecture());
		response.put("distribution", distribution);
		response.put("component", component);
		json(ctx, published.stored() ? 201 : 200, response);
	}
	
	/**
	 * Publishes a package into the pool of a distribution and component, its name, version and architecture are read from its control file.<br>
	 * The blob is released if the package is rejected or already stored.<br>
	 */
	@NonNull
	private Published publish(@NonNull RepositoryAccess access, @NonNull String distribution, @NonNull String component, @NonNull StoredBlob blob) throws Exception {
		RepositoryEntity repository = access.repository();
		Principal principal = access.principal();
		try {
			Control control;
			try (InputStream input = this.services.artifacts().blobStore().open(blob.sha256())) {
				control = DebianPackage.readControl(input);
			}
			String packageName = required(control, "Package", PACKAGE);
			// The package is only known from its control file, a package the caller may not publish is rejected after the upload
			if (!access.allows(AccessLevel.WRITE, packageName)) {
				throw access.forbidden(AccessLevel.WRITE, packageName);
			}
			String version = required(control, "Version", VERSION);
			String architecture = required(control, "Architecture", ARCHITECTURE);
			String path = poolPath(distribution, component, packageName, version, architecture);
			
			boolean stored;
			try {
				stored = this.store(repository, path, blob, packageName, version, fileMetadata(distribution, component, architecture, control), versionMetadata(control), username(principal));
			} catch (SqlException e) {
				// A concurrent upload of the same path committed first, identical content is not a conflict
				FileEntity winner = SqlErrors.isUniqueViolation(e) ? this.services.artifacts().get(repository.name(), path) : null;
				if (winner == null || !winner.sha256().equals(blob.sha256())) {
					throw e;
				}
				stored = false;
			}
			if (!stored) {
				this.services.artifacts().releaseBlobs(List.of(PathRepositoryHandler.fakeFile(repository, blob)));
			}
			return new Published(path, packageName, version, architecture, stored);
		} catch (InvalidPackageException e) {
			this.services.artifacts().releaseBlobs(List.of(PathRepositoryHandler.fakeFile(repository, blob)));
			throw HttpError.badRequest(e.getMessage());
		} catch (HttpError | SqlException e) {
			this.services.artifacts().releaseBlobs(List.of(PathRepositoryHandler.fakeFile(repository, blob)));
			if (e instanceof SqlException sql && SqlErrors.isUniqueViolation(sql)) {
				throw HttpError.conflict("Package already exists");
			}
			throw e;
		}
	}
	
	/**
	 * Publishes a {@code .deb} of the web ui into the distribution and the component of the fields {@code distribution} and {@code component}.<br>
	 */
	@Override
	public Upload.@NonNull Result upload(@NonNull Upload upload) throws Exception {
		Upload.Part file = upload.requireFile("file");
		String distribution = requireName("distribution", upload.requireField("distribution"));
		String component = requireName("component", Objects.requireNonNullElse(upload.field("component"), "main"));
		Published published = this.publish(upload.access(), distribution, component, file.blob());
		return new Upload.Result(published.packageName(), published.version(), List.of(published.path()), published.stored());
	}
	
	/**
	 * Promotes the packages of a version, of every distribution and architecture, into the pool of the target.<br>
	 * The distribution and the component of the request move them into another one, a cached package of a remote repository has no
	 * distribution in its path, so it needs the distribution of the request.<br>
	 */
	@Override
	protected @NonNull PromotedVersion planPromotion(@NonNull Promotion promotion, @NonNull String packageName, @NonNull String version) throws Exception {
		PromotedVersion plan = super.planPromotion(promotion, packageName, version);
		if (promotion.distribution() != null) {
			requireName("distribution", promotion.distribution());
		}
		if (promotion.component() != null) {
			requireName("component", promotion.component());
		}
		List<PromotedFile> files = new ArrayList<>();
		for (PromotedFile file : plan.files()) {
			ObjectNode metadata = Json.parseObject(file.metadata());
			String distribution = promotion.distribution() != null ? promotion.distribution() : Json.text(metadata, "distribution");
			String component = promotion.component() != null ? promotion.component() : Json.text(metadata, "component");
			String architecture = Json.text(metadata, "architecture");
			if (distribution == null) {
				throw HttpError.badRequest("The package " + file.path() + " belongs to no distribution, name the distribution to copy it into");
			}
			if (component == null || architecture == null) {
				throw HttpError.conflict("The package " + file.path() + " has no component or architecture");
			}
			metadata.put("distribution", distribution);
			metadata.put("component", component);
			files.add(new PromotedFile(poolPath(distribution, component, packageName, version, architecture), file.blob(), CONTENT_TYPE, packageName, version, Json.write(metadata), file.source(), true));
		}
		return plan.withFiles(files);
	}
	
	/**
	 * Promotes while no upload or delete changes the versions of the target or the source, like an upload.<br>
	 */
	@Override
	public Promotion.@NonNull Result promote(@NonNull Promotion promotion) throws Exception {
		String target = promotion.target().repository().name();
		String source = promotion.source().repository().name();
		// Locked in the order of the names, so two promotions in opposite directions can not wait for each other
		Object first = REPOSITORY_LOCKS.computeIfAbsent(target.compareTo(source) <= 0 ? target : source, _ -> new Object());
		Object second = REPOSITORY_LOCKS.computeIfAbsent(target.compareTo(source) <= 0 ? source : target, _ -> new Object());
		synchronized (first) {
			synchronized (second) {
				return super.promote(promotion);
			}
		}
	}
	
	/**
	 * A published package.<br>
	 *
	 * @param stored Whether it was stored, false if the identical file was already stored
	 */
	private record Published(@NonNull String path, @NonNull String packageName, @NonNull String version, @NonNull String architecture, boolean stored) {}
	
	/**
	 * Stores the package in one transaction.<br>
	 * Uploads and deletes of a repository are serialized, otherwise deleting the last file of a version could remove the
	 * version while a concurrent upload adds another architecture of it, leaving a file without version.<br>
	 *
	 * @return false if the identical file is already stored
	 */
	private boolean store(@NonNull RepositoryEntity repository, @NonNull String path, @NonNull StoredBlob blob, @NonNull String packageName, @NonNull String version, @NonNull String fileMetadata, @NonNull String versionMetadata, @Nullable String createdBy) throws SqlException {
		synchronized (REPOSITORY_LOCKS.computeIfAbsent(repository.name(), _ -> new Object())) {
			return this.services.artifacts().transaction(work -> {
				FileEntity existing = this.services.artifacts().get(work, repository.name(), path);
				if (existing != null && existing.sha256().equals(blob.sha256())) {
					return false;
				}
				if (existing != null && !repository.allowRedeploy()) {
					throw HttpError.conflict("Package already exists: " + path);
				}
				if (existing == null) {
					this.services.artifacts().insert(work, repository.name(), path, blob, CONTENT_TYPE, packageName, version, fileMetadata, createdBy);
				} else {
					this.services.artifacts().put(work, repository.name(), path, blob, CONTENT_TYPE, packageName, version, fileMetadata, createdBy);
					// The epoch is not part of the file name, a redeploy of 1:1.0 replaces the file of 1.0 and that version goes with it
					this.deleteVersionWithoutFiles(work, repository, existing);
				}
				this.services.packages().upsert(work, repository.name(), packageName, version, versionMetadata, createdBy);
				return true;
			});
		}
	}
	
	/**
	 * Deletes the version of a removed file once no file of it is left, the version is shared by architectures and distributions.<br>
	 */
	private void deleteVersionWithoutFiles(@NonNull UnitOfWork work, @NonNull RepositoryEntity repository, @NonNull FileEntity file) throws SqlException {
		if (file.packageName() != null && file.version() != null && this.services.artifacts().listByVersion(work, repository.name(), file.packageName(), file.version()).isEmpty()) {
			this.services.packages().delete(work, repository.name(), file.packageName(), file.version());
		}
	}
	
	private void delete(@NonNull Context ctx, @NonNull RepositoryEntity repository, @NonNull String path) throws Exception {
		RepositoryAccess access = this.authorizeAny(ctx, repository, AccessLevel.DELETE);
		boolean deleted;
		synchronized (REPOSITORY_LOCKS.computeIfAbsent(repository.name(), _ -> new Object())) {
			deleted = this.services.artifacts().transaction(work -> {
				FileEntity file = this.services.artifacts().get(work, repository.name(), path);
				if (file == null) {
					return false;
				}
				access.requireFound(AccessLevel.DELETE, file.packageName(), HttpError::notFound);
				this.services.artifacts().delete(work, repository.name(), path);
				this.deleteVersionWithoutFiles(work, repository, file);
				return true;
			});
		}
		if (!deleted) {
			throw HttpError.notFound();
		}
		ctx.status(204);
	}
	
	/**
	 * The generated indexes of one distribution.<br>
	 *
	 * @param fingerprint The hash of the stored packages the indexes were generated from
	 * @param date The time of the generation, used as {@code Date}, {@code Last-Modified} and signature time, always after the previous generation
	 * @param files The indexes by their path below {@code dists/{distribution}/}
	 * @param byHash The {@code Packages} files by {@code {component}/binary-{arch}/{algorithm}/{digest}} of this generation,
	 * followed by up to {@link #BY_HASH_GENERATIONS} earlier ones, so a client that fetched an older InRelease still finds its indexes
	 */
	private record Snapshot(@NonNull String fingerprint, @NonNull Instant date, @NonNull Map<String, byte[]> files, @NonNull List<Map<String, byte[]>> byHash) {}
}
