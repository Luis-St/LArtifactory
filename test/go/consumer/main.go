// Command consumer builds against the module uploaded to LArtifactory.
package main

import (
	"fmt"

	"example.com/lartifactory/Greeter"
)

func main() {
	fmt.Println(greeter.Greeting("consumer"))
}
