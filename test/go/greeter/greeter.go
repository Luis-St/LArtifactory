// Package greeter is the module the repository tests upload to LArtifactory.
package greeter

// Greeting returns the greeting of the test module for the name.
func Greeting(name string) string {
	return "hello " + name + " from lartifactory-test-greeter"
}
