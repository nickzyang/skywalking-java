# Camel Netty HTTP Plugin Build Manual

This manual records how to build the optional `camel-netty-http-3.18.x-plugin` from IntelliJ IDEA Maven and how to manage plugin branches when the runtime agent is Apache SkyWalking Java Agent 9.5.0.

## 1. Build From IntelliJ IDEA Maven

### Why IDEA Lifecycle Build May Fail

Do not run `clean` and `package` from the plugin module lifecycle directly unless all required SkyWalking modules have already been installed into the local Maven repository.

The plugin depends on reactor artifacts such as `apm-agent-core`, `java-agent-util`, and `apm-test-tools`. The command line build works because it uses:

```bash
./mvnw -pl apm-sniffer/optional-plugins/camel-netty-http-3.18.x-plugin -am -DskipTests package
```

The `-am` flag means "also make required projects". IntelliJ IDEA's module lifecycle button usually runs Maven only inside the selected module, so Maven tries to resolve those SkyWalking artifacts from the local or remote repository instead of building them from the current source tree.

### Recommended IDEA Run Configuration

Create a Maven run configuration:

1. Open **Run | Edit Configurations...**.
2. Add a new **Maven** configuration.
3. Set **Working directory** to the repository root.
4. Set **Command line** to:

```bash
clean package -pl apm-sniffer/optional-plugins/camel-netty-http-3.18.x-plugin -am -Dmaven.test.skip=true
```

5. Use JDK 17 or newer as the Maven runner JRE.
6. Prefer the Maven Wrapper from the root project when IDEA asks for Maven home.

### Build The Whole Optional Plugins Reactor

If you need all optional plugins:

```bash
clean package -pl apm-sniffer/optional-plugins -am -Dmaven.test.skip=true
```

### Build The Whole Agent

If you need a full local agent package:

```bash
clean package -Dmaven.test.skip=true
```

### Alternative: Install Reactor Artifacts First

If you still want to use the plugin module lifecycle button, first install the required SkyWalking artifacts from the repo root:

```bash
./mvnw install -DskipTests
```

After that, the module lifecycle build has a better chance to resolve dependencies locally. This is less reliable for daily development than using a root Maven run configuration with `-pl` and `-am`.

## 2. Branch And Rebuild Workflow For Agent 9.5.0

### Rule

Build the plugin against the same SkyWalking Java Agent source version as the runtime agent you deploy with.

A plugin built from `9.7.0-SNAPSHOT` may work with a 9.5.0 runtime if the agent plugin APIs it uses are binary compatible, but the production artifact should be built from the 9.5.0 source line when the runtime agent is 9.5.0.

### First 9.5.0 Plugin Branch

Start from the official 9.5.0 tag:

```bash
git fetch --tags origin
git checkout -b camel-netty-http-9.5.0 v9.5.0
```

If the tag name in the local repository is different, list tags and choose the official 9.5.0 tag:

```bash
git tag --list '*9.5.0*'
```

Apply the Camel plugin changes onto this branch. Use cherry-pick if the change already exists as one or more commits:

```bash
git cherry-pick <camel-plugin-commit>
```

If the change is not committed yet on another branch, commit it there first, then cherry-pick the commit onto `camel-netty-http-9.5.0`.

Build the plugin:

```bash
./mvnw clean package -pl apm-sniffer/optional-plugins/camel-netty-http-3.18.x-plugin -am -Dmaven.test.skip=true
```

The production jar should come from:

```text
apm-sniffer/optional-plugins/camel-netty-http-3.18.x-plugin/target/apm-camel-netty-http-3.18.x-plugin-9.5.0.jar
```

Deploy this jar with the 9.5.0 SkyWalking Java Agent.

### Build For Current Main Or A Newer Agent Version

Create a separate branch based on the target source line:

```bash
git checkout main
git pull
git checkout -b camel-netty-http-main
```

Cherry-pick the plugin commit from the 9.5.0 branch:

```bash
git cherry-pick <camel-plugin-commit-from-camel-netty-http-9.5.0>
```

Resolve conflicts if the optional plugin parent POM or Netty HTTP plugin changed, then build:

```bash
./mvnw clean package -pl apm-sniffer/optional-plugins/camel-netty-http-3.18.x-plugin -am -Dmaven.test.skip=true
```

### Upgrade Pattern

For every runtime agent version, keep a matching plugin branch:

```text
camel-netty-http-9.5.0
camel-netty-http-9.6.0
camel-netty-http-9.7.0
camel-netty-http-main
```

When upgrading the runtime agent:

1. Create a new branch from the target SkyWalking tag.
2. Cherry-pick the Camel plugin commit from the previous plugin branch.
3. Fix compile conflicts if the SkyWalking plugin APIs changed.
4. Build with the root reactor command using `-pl` and `-am`.
5. Test in the gateway with the same runtime agent version.
6. Ship the jar whose version matches that runtime agent.

### What Requires Code Changes

Usually, no code change is needed if the SkyWalking agent plugin APIs used by this plugin remain compatible.

Code changes are required when:

1. SkyWalking changes the plugin interceptor APIs used by the module.
2. Netty HTTP instrumentation internals change in the target SkyWalking source line.
3. Camel `camel-netty-http` changes the target class or method, especially `org.apache.camel.component.netty.http.handlers.HttpServerChannelHandler#channelRead0`.
4. Runtime testing shows span lifecycle, async finish, or context propagation regressions.

When none of these changed, rebuild the same plugin source against the target agent source line and retest.
