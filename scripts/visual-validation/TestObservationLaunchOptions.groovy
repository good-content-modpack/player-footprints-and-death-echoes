// Usage: run with the pinned Groovy classpath, passing export-observation-launches.gradle.
// Parsing the source does not evaluate the init script or execute any Gradle tasks.
def classes = new GroovyClassLoader(this.class.classLoader)
classes.parseClass(new File(args[0]))
def options = classes.loadClass('ObservationLaunchOptions')

def base = ['java', 'Launcher', '--quickPlayMultiplayer', '127.0.0.1:25585']
def alice = options.cloneClient(base, 'TracesAlice', '/unit/client-a')
def bob = options.cloneClient(base + ['--gameDir=/old', '--username', 'old', '--uuid', 'legacy'], 'TracesBob', '/unit/client-b')
assert !base.contains('--gameDir')
assert alice.takeRight(6).take(4) == ['--gameDir', '/unit/client-a', '--username', 'TracesAlice']
assert bob.takeRight(6).take(4) == ['--gameDir', '/unit/client-b', '--username', 'TracesBob']
assert alice.last() != bob.last()
assert UUID.fromString(alice.last()).version() == 3
assert UUID.fromString(bob.last()).version() == 3

[['--username'], ['--username='], ['--username', '--uuid', 'uuid'], ['--username', 'a', '--username=b']].each { malformed ->
    try {
        options.cloneClient(base + malformed, 'TracesAlice', '/unit/client-a')
        throw new AssertionError("accepted malformed options: ${malformed}")
    } catch (org.gradle.api.GradleException expected) { }
}

def jvm = ['-Xmx2G', '-javaagent:/unit/provider.jar']
assert options.argv('java', jvm, '/unit/classpath', 'Launcher', ['--nogui']) ==
       ['java', '-Xmx2G', '-javaagent:/unit/provider.jar', '-cp', '/unit/classpath', 'Launcher', '--nogui']
println('launch option normalization and combined JVM argv checks passed')
