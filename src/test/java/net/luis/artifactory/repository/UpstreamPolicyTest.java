package net.luis.artifactory.repository;

import org.junit.jupiter.api.Test;

import java.net.InetAddress;
import java.net.URI;

import static org.junit.jupiter.api.Assertions.*;

class UpstreamPolicyTest {
	
	private static InetAddress[] addresses(String... literals) throws Exception {
		InetAddress[] result = new InetAddress[literals.length];
		for (int i = 0; i < literals.length; i++) {
			result[i] = InetAddress.getByName(literals[i]);
		}
		return result;
	}
	
	@Test
	void internalAddresses() throws Exception {
		for (String address : new String[] { "127.0.0.1", "10.1.2.3", "172.16.0.1", "192.168.1.1", "169.254.169.254", "100.64.0.1", "0.0.0.0", "::1", "fd00::1", "fe80::1" }) {
			assertTrue(UpstreamPolicy.isInternal(InetAddress.getByName(address)), address);
		}
		for (String address : new String[] { "8.8.8.8", "151.101.0.223", "100.128.0.1", "2a04:4e42::223" }) {
			assertFalse(UpstreamPolicy.isInternal(InetAddress.getByName(address)), address);
		}
	}
	
	@Test
	void publicUpstreamCanNotLinkInternalHosts() throws Exception {
		InetAddress[] upstream = addresses("151.101.0.223");
		assertTrue(UpstreamPolicy.allows(upstream, addresses("151.101.64.223")), "a public file host");
		assertFalse(UpstreamPolicy.allows(upstream, addresses("169.254.169.254")), "the cloud metadata service");
		assertFalse(UpstreamPolicy.allows(upstream, addresses("10.0.0.5")), "a private address");
		assertFalse(UpstreamPolicy.allows(upstream, addresses("8.8.8.8", "127.0.0.1")), "a host with one internal address");
		assertFalse(UpstreamPolicy.allows(new InetAddress[0], addresses("127.0.0.1")), "an unresolvable upstream");
	}
	
	@Test
	void internalUpstreamMayLinkInternalHosts() throws Exception {
		assertTrue(UpstreamPolicy.allows(addresses("10.0.0.2"), addresses("10.0.0.5")));
		assertTrue(UpstreamPolicy.allows(addresses("127.0.0.1"), addresses("8.8.8.8")));
	}
	
	@Test
	void upstreamHostAndSchemes() {
		assertTrue(UpstreamPolicy.allows(URI.create("http://169.254.169.254/repo"), URI.create("http://169.254.169.254/other")), "the configured upstream itself");
		assertFalse(UpstreamPolicy.allows(URI.create("https://pypi.org/simple"), URI.create("file:///etc/passwd")));
		assertFalse(UpstreamPolicy.allows(URI.create("https://pypi.org/simple"), URI.create("ftp://pypi.org/file")));
	}
	
	@Test
	void sameOrigin() {
		assertTrue(UpstreamPolicy.sameOrigin(URI.create("https://Repo.example.com/maven"), URI.create("https://repo.example.com:443/other")));
		assertFalse(UpstreamPolicy.sameOrigin(URI.create("https://repo.example.com/maven"), URI.create("http://repo.example.com/maven")));
		assertFalse(UpstreamPolicy.sameOrigin(URI.create("https://repo.example.com/maven"), URI.create("https://files.example.com/maven")));
		assertFalse(UpstreamPolicy.sameOrigin(URI.create("http://localhost:8080/a"), URI.create("http://localhost:8081/a")));
	}
}
