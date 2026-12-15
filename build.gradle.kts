plugins {
	java
	id("com.gradleup.shadow") version "9.6.1"
	id("one.epicsoft.depcheck") version "0.6.1"
}

group = "net.luis"
version = "2.2.0"

java {
	toolchain {
		languageVersion.set(JavaLanguageVersion.of(25))
	}
}

repositories {
	mavenCentral()
	maven {
		url = uri("https://artifact.luis-st.net/maven/libraries/")
	}
}

dependencies {
	// LUtils
	implementation(libs.lutils)
	
	// Utility
	implementation(libs.apache.commons.lang3)
	implementation(libs.google.guava) {
		exclude(group = "org.checkerframework")
		exclude(group = "com.google.code.findbugs")
		exclude(group = "com.google.errorprone")
		exclude(group = "com.google.j2objc")
	}
	
	// Javalin
	implementation(libs.javalin)
	implementation(libs.javalin.bundle) {
		exclude(group = "ch.qos.logback", module = "logback-classic")
	}
	
	// OpenAPI
	implementation(libs.javalin.openapi.plugin)
	implementation(libs.javalin.swagger.plugin)
	annotationProcessor(libs.javalin.openapi.annotation.processor)
	
	// Jackson JSON
	implementation(libs.jackson.databind)
	
	// Logging
	implementation(libs.log4j2.api)
	implementation(libs.log4j2.core)
	implementation(libs.log4j2.slf4j2.impl)
	
	// Database
	implementation(libs.hikaricp)
	runtimeOnly(libs.postgresql)
	
	// Nullability
	implementation(libs.jspecify)
	
	// Debian packages: OpenPGP signing of the repository indexes, xz and zstd compressed control archives
	implementation(libs.bouncycastle.bcpg)
	implementation(libs.xz)
	implementation(libs.aircompressor)
	
	// Storage locations reached over sftp, e.g. a Hetzner Storage Box
	implementation(libs.sshd.core)
	implementation(libs.sshd.sftp)
	
	// Testing
	testImplementation(platform("org.junit:junit-bom:6.1.3"))
	testImplementation("org.junit.jupiter:junit-jupiter")
	// Integration tests against a real PostgreSQL, skipped when no docker daemon is available
	testImplementation(libs.testcontainers.postgresql)
	testImplementation(libs.testcontainers.junit.jupiter)
	testRuntimeOnly("org.junit.platform:junit-platform-launcher")
}

tasks.test {
	useJUnitPlatform()
	// See the ENTRYPOINT in the Dockerfile, the zstd decoder of aircompressor uses sun.misc.Unsafe
	jvmArgs("--sun-misc-unsafe-memory-access=allow")
}

// Fails the build on any newer stable version of a library, a plugin or the Gradle wrapper
depsUpdate {
	failOnUpdates = true
	// LUtils is not on Maven Central, so deps.dev does not know it
	mavenRepositories = listOf("https://artifact.luis-st.net/maven/libraries/")
}

// Web ui, built with npm into ui/dist and packaged below /ui in the jar (skip with -PskipUi, e.g. if ui/dist was built separately)
val npm = if (System.getProperty("os.name").lowercase().contains("windows")) "npm.cmd" else "npm"
val skipUi = providers.gradleProperty("skipUi").isPresent

val installUi = tasks.register<Exec>("installUi") {
	description = "Installs the dependencies of the web ui"
	group = "ui"
	
	workingDir = file("ui")
	commandLine(npm, "ci", "--no-audit", "--no-fund")
	inputs.files("ui/package.json", "ui/package-lock.json")
	outputs.dir("ui/node_modules")
}

val buildUi = tasks.register<Exec>("buildUi") {
	description = "Builds the web ui into ui/dist"
	group = "ui"
	
	dependsOn(installUi)
	workingDir = file("ui")
	commandLine(npm, "run", "build")
	inputs.dir("ui/src")
	inputs.dir("ui/public")
	inputs.files("ui/index.html", "ui/package.json", "ui/package-lock.json", "ui/tsconfig.json", "ui/vite.config.ts")
	outputs.dir("ui/dist")
}

tasks.processResources {
	if (!skipUi) {
		dependsOn(buildUi)
	}
	from("ui/dist") {
		into("ui")
	}
}

tasks.register<JavaExec>("run") {
	description = "Runs the application"
	group = "api"
	
	mainClass.set("net.luis.artifactory.Application")
	classpath = sourceSets["main"].runtimeClasspath
	
	enableAssertions = true
	jvmArgs("--sun-misc-unsafe-memory-access=allow")
	standardInput = System.`in`
	args = listOf()
	environment("ARTIFACTORY_PORT", "8080")
	environment("ARTIFACTORY_DB_URL", "jdbc:postgresql://localhost:5432/artifactory")
	environment("ARTIFACTORY_DB_USERNAME", "artifactory")
	environment("ARTIFACTORY_DB_PASSWORD", "artifactory")
	environment("ARTIFACTORY_ADMIN_PASSWORD", "admin")
	environment("ARTIFACTORY_ENABLE_API_DOCS", "true")
	environment("ARTIFACTORY_STORAGE_PATH", layout.buildDirectory.dir("data").get().asFile.absolutePath)
}

val generateOpenApi = tasks.register("generateOpenApi") {
	description = "Generates the OpenAPI specification file"
	group = "api"
	
	dependsOn(tasks.compileJava)
	
	val source = layout.buildDirectory.file("classes/java/main/openapi-plugin/openapi-default.json")
	val target = layout.projectDirectory.file("openapi.json")
	
	// The annotation processor only emits the paths and schemas, the api info is applied at runtime by the
	// OpenApiPlugin in Application.java. Inject the same info here so the committed spec matches what is served.
	// Keep the title, version and description in sync with Application.java.
	val infoTitle = project.name
	val infoVersion = project.version.toString()
	val infoDescription = "Artifact repository management API"
	
	inputs.file(source)
	inputs.property("infoTitle", infoTitle)
	inputs.property("infoVersion", infoVersion)
	inputs.property("infoDescription", infoDescription)
	outputs.file(target)
	
	doLast {
		val placeholder = "  \"info\" : {\n    \"title\" : \"\",\n    \"version\" : \"\"\n  },"
		val info = "  \"info\" : {\n    \"title\" : \"$infoTitle\",\n    \"version\" : \"$infoVersion\",\n    \"description\" : \"$infoDescription\"\n  },"
		val generated = source.get().asFile.readText()
		require(generated.contains(placeholder)) {
			"Could not find the expected empty info block in the generated OpenAPI spec. " +
					"The OpenAPI tooling output changed, update generateOpenApi to keep openapi.json in sync with Application.java."
		}
		// The security schemes are configured at runtime as well, basic auth with the password and bearer auth with a session
		// or an access token, either one satisfies the global requirement
		val components = "  \"components\" : {\n"
		require(generated.contains(components)) {
			"Could not find the components block in the generated OpenAPI spec, update generateOpenApi."
		}
		val schemes = components +
				"    \"securitySchemes\" : {\n" +
				"      \"basicAuth\" : {\n        \"type\" : \"http\",\n        \"scheme\" : \"basic\"\n      },\n" +
				"      \"bearerAuth\" : {\n        \"type\" : \"http\",\n        \"scheme\" : \"bearer\"\n      }\n" +
				"    },\n"
		val security = "  \"security\" : [ {\n    \"basicAuth\" : [ ]\n  }, {\n    \"bearerAuth\" : [ ]\n  } ],\n"
		target.asFile.writeText(generated.replace(placeholder, info).replace(components, security + schemes))
	}
}

tasks.compileJava {
	finalizedBy(generateOpenApi)
}

tasks.shadowJar {
	group = "api"
	
	archiveClassifier.set("")
	mergeServiceFiles()
	manifest {
		attributes("Main-Class" to "net.luis.artifactory.Application")
	}
}
