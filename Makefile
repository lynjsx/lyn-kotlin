# Lyn Kotlin. `make` is all that a newcomer needs: a JDK (17 or newer), curl and unzip.
KOTLIN_VERSION := 2.5.0
KOTLIN_SHA256 := eed3e0c994d7588d27f74e80c5623a97118006d78ed2c5bb756af97903815a27
# An unpacked compiler of that version may be used instead of the download: make LYNK_KOTLIN=/path/to/kotlinc
LYNK_KOTLIN ?= $(CURDIR)/build/kotlinc
KOTLIN_JAR := $(LYNK_KOTLIN)/lib/kotlin-compiler.jar
JAVA := $(if $(JAVA_HOME),$(JAVA_HOME)/bin/java,java)
JAVAC := $(if $(JAVA_HOME),$(JAVA_HOME)/bin/javac,javac)
JAR := $(if $(JAVA_HOME),$(JAVA_HOME)/bin/jar,jar)
JAVA_SOURCES := $(shell find server/java -name '*.java')
KOTLIN_SOURCES := $(shell find src -name '*.kt')
RESOURCES := $(shell find server/resources resources runtime/dist -type f)

# One suite: make test-core. They need Node and jsdom: npm ci
SUITES := core same secrets language studio lsp docs lessons cli demos

.PHONY: all test clean runtime $(SUITES:%=test-%)
all: build/lynk.jar

build/kotlinc.zip:
	mkdir -p build
	curl -fsSL -o build/kotlinc.zip.part https://github.com/JetBrains/kotlin/releases/download/v$(KOTLIN_VERSION)/kotlin-compiler-$(KOTLIN_VERSION).zip
	echo "$(KOTLIN_SHA256)  build/kotlinc.zip.part" | shasum -a 256 -c -
	mv build/kotlinc.zip.part build/kotlinc.zip

$(CURDIR)/build/kotlinc/lib/kotlin-compiler.jar: build/kotlinc.zip
	cd build && unzip -q -o kotlinc.zip && touch kotlinc/lib/kotlin-compiler.jar

build/.server: $(JAVA_SOURCES)
	rm -rf build/server && mkdir -p build/server
	@$(JAVAC) --release 17 -nowarn -Xlint:none -g -d build/server $(JAVA_SOURCES)
	touch $@

build/.kotlin: build/.server $(KOTLIN_SOURCES) | $(KOTLIN_JAR)
	rm -rf build/kotlin && mkdir -p build/kotlin
	$(JAVA) -Xmx1400m -cp $(KOTLIN_JAR) org.jetbrains.kotlin.cli.jvm.K2JVMCompiler -nowarn -no-reflect -no-stdlib -jvm-target 17 -java-parameters -module-name lynk \
	  -cp build/server:$(KOTLIN_JAR):$(LYNK_KOTLIN)/lib/kotlin-stdlib.jar -d build/kotlin $(KOTLIN_SOURCES)
	touch $@

build/lynk.jar: build/.server build/.kotlin $(RESOURCES)
	rm -rf build/jar && mkdir -p build/jar/dev/lyn/runtime/dist
	cp -R build/server/. build/kotlin/. server/resources/. resources/. build/jar/
	cp runtime/dist/* build/jar/dev/lyn/runtime/dist/
	$(JAR) cf $@ -C build/jar .
	rm -rf build/jar
	echo "$(LYNK_KOTLIN)" > build/kotlin-home

test: all
	$(MAKE) -j2 $(SUITES:%=test-%)

$(SUITES:%=test-%): test-%: build/lynk.jar
	node tests/$*.mjs

# After a change in runtime/*.js: the files that pages load
runtime:
	node runtime/build.mjs

clean:
	rm -rf build
