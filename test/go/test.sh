#!/usr/bin/env bash
# Go module proxy: upload module zips with curl, then resolve, download and build with the go command.
# Requires: go, python3

fresh_work_dir go
GO_DIR="$WORK_DIR/go"
PROXY="$ARTIFACTORY_URL/go/go-local"
MODULE="example.com/lartifactory/Greeter"
# The proxy protocol escapes upper case letters, the module path tests that the server unescapes them
ESCAPED="example.com/lartifactory/!greeter"
export GOPATH="$GO_DIR/gopath" GOMODCACHE="$GO_DIR/gopath/pkg/mod" GOCACHE="$GO_DIR/cache" GOFLAGS=-modcacherw GOTOOLCHAIN=local
# The test modules are not in the public checksum database
export GONOSUMDB="example.com/lartifactory/*"

# readable_by_go <repository>: the go command sends credentials over https only, from the .netrc entry of the host with its port,
# and refuses credentials in an http proxy url, so over http the repository is made public for the go command
readable_by_go() {
	if [[ "$ARTIFACTORY_URL" == https://* ]]; then
		printf 'machine %s\nlogin lat-reader\npassword %s\n' "${HOST_PORT%%/*}" "$READER_TOKEN" > "$GO_DIR/netrc"
		export NETRC="$GO_DIR/netrc"
	else
		api -o /dev/null -X PATCH "$ARTIFACTORY_URL/api/repositories/go/$1" -d '{"publicRead":true}'
	fi
}

# module_zip <directory> <module> <version> <zip>: zips the files of a module below {module}@{version}/ as the go command expects
module_zip() {
	python3 - "$@" <<'PYTHON'
import os, sys, zipfile
source, module, version, target = sys.argv[1:5]
with zipfile.ZipFile(target, "w", zipfile.ZIP_DEFLATED) as archive:
	for root, _, files in os.walk(source):
		for name in sorted(files):
			path = os.path.join(root, name)
			archive.write(path, f"{module}@{version}/" + os.path.relpath(path, source).replace(os.sep, "/"))
PYTHON
}

# Upload
module_zip "$GO_DIR/greeter" "$MODULE" v0.1.0 "$GO_DIR/greeter-v0.1.0.zip"
module_zip "$GO_DIR/greeter" "$MODULE" v0.2.0-rc.1 "$GO_DIR/greeter-v0.2.0-rc.1.zip"
check_status "upload of Greeter v0.1.0" 201 -u "lat-ci:$CI_TOKEN" -T "$GO_DIR/greeter-v0.1.0.zip" "$PROXY/$ESCAPED/@v/v0.1.0.zip"
check_status "upload of the identical zip again changes nothing" 200 -u "lat-ci:$CI_TOKEN" -T "$GO_DIR/greeter-v0.1.0.zip" "$PROXY/$ESCAPED/@v/v0.1.0.zip"
echo "// changed" >> "$GO_DIR/greeter/greeter.go"
module_zip "$GO_DIR/greeter" "$MODULE" v0.1.0 "$GO_DIR/greeter-changed.zip"
check_status "upload of another zip as v0.1.0 is rejected" 409 -u "lat-ci:$CI_TOKEN" -T "$GO_DIR/greeter-changed.zip" "$PROXY/$ESCAPED/@v/v0.1.0.zip"
check_status "upload with a read only token is rejected" 403 -u "lat-reader:$READER_TOKEN" -T "$GO_DIR/greeter-v0.2.0-rc.1.zip" "$PROXY/$ESCAPED/@v/v0.2.0-rc.1.zip"
check_status "upload of a zip with another version prefix is rejected" 400 -u "lat-ci:$CI_TOKEN" -T "$GO_DIR/greeter-v0.1.0.zip" "$PROXY/$ESCAPED/@v/v0.3.0.zip"
check_status "upload of Greeter v0.2.0-rc.1" 201 -u "lat-ci:$CI_TOKEN" -T "$GO_DIR/greeter-v0.2.0-rc.1.zip" "$PROXY/$ESCAPED/@v/v0.2.0-rc.1.zip"

# Proxy protocol
AUTH=(-u "lat-reader:$READER_TOKEN")
check_status "anonymous access is rejected" 401 "$PROXY/$ESCAPED/@v/list"
check_equals "list has the versions" "v0.1.0 v0.2.0-rc.1" "$(curl -sS "${AUTH[@]}" "$PROXY/$ESCAPED/@v/list" | tr '\n' ' ' | xargs)"
check_equals "info has the version" "v0.1.0" "$(json_get "$(curl -sS "${AUTH[@]}" "$PROXY/$ESCAPED/@v/v0.1.0.info")" "data['Version']")"
check_contains "mod is the go.mod of the zip" "module $MODULE" "$(curl -sS "${AUTH[@]}" "$PROXY/$ESCAPED/@v/v0.1.0.mod")"
check_equals "latest is the release, not the newer pre-release" "v0.1.0" "$(json_get "$(curl -sS "${AUTH[@]}" "$PROXY/$ESCAPED/@latest")" "data['Version']")"
check_status "an unescaped upper case module path is not found" 404 "${AUTH[@]}" "$PROXY/$MODULE/@v/list"
check_status "a local repository does not proxy the checksum database" 404 "${AUTH[@]}" "$PROXY/sumdb/sum.golang.org/supported"

# Build
readable_by_go go-local
READER_PROXY="$PROXY"
cd "$GO_DIR/consumer" || return
check "go mod tidy resolves Greeter from the proxy" env GOPROXY="$READER_PROXY" go mod tidy
check_equals "consumer builds against the proxy and runs" "hello consumer from lartifactory-test-greeter" "$(GOPROXY="$READER_PROXY" go run . 2>&1 | tail -n 1)"
check_contains "go.sum lists the module" "$MODULE v0.1.0 h1:" "$(cat go.sum)"
check_equals "go list shows all versions" "$MODULE v0.1.0 v0.2.0-rc.1" "$(GOPROXY="$READER_PROXY" go list -m -versions "$MODULE" 2>&1 | tail -n 1)"
check_equals "go resolves @latest to the release" "v0.1.0" "$(GOPROXY="$READER_PROXY" go list -m -f '{{.Version}}' "$MODULE@latest" 2>&1 | tail -n 1)"
check_equals "go downloads the pre-release" "v0.2.0-rc.1" "$(GOPROXY="$READER_PROXY" go mod download -json "$MODULE@v0.2.0-rc.1" | python3 -c 'import json,sys; data=json.load(sys.stdin); print(data.get("Error") or data["Version"])')"

# Remote and virtual proxies of go-local
create_proxies go "$PROXY"
# A virtual repository only resolves the members the caller can read
readable_by_go go-remote
readable_by_go go-virtual
VIRTUAL_PROXY="$ARTIFACTORY_URL/go/go-virtual"
go clean -modcache
check_equals "consumer builds against the virtual proxy" "hello consumer from lartifactory-test-greeter" "$(GOPROXY="$VIRTUAL_PROXY" go run . 2>&1 | tail -n 1)"
check_equals "virtual list has the versions of the remote member" "v0.1.0 v0.2.0-rc.1" "$(curl -sS "${AUTH[@]}" "$ARTIFACTORY_URL/go/go-virtual/$ESCAPED/@v/list" | tr '\n' ' ' | xargs)"
check_contains "cached modules are listed in the remote proxy" "\"name\":\"$MODULE\"" "$(curl -sS "${AUTH[@]}" "$ARTIFACTORY_URL/api/repositories/go/go-remote/packages")"
check_status "uploading to the virtual proxy is rejected" 405 -u "lat-ci:$CI_TOKEN" -T "$GO_DIR/greeter-v0.1.0.zip" "$ARTIFACTORY_URL/go/go-virtual/$ESCAPED/@v/v0.1.0.zip"

# Delete
check_status "reader can not delete a version" 403 "${AUTH[@]}" -X DELETE "$PROXY/$ESCAPED/@v/v0.2.0-rc.1"
check_status "delete of v0.2.0-rc.1" 204 -H "Authorization: Bearer $ADMIN_TOKEN" -X DELETE "$PROXY/$ESCAPED/@v/v0.2.0-rc.1"
check_equals "the deleted version is no longer listed" "v0.1.0" "$(curl -sS "${AUTH[@]}" "$PROXY/$ESCAPED/@v/list" | xargs)"

cd "$TEST_DIR" || return
