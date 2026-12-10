# Docker-dependent tests in hosted partitions

The December 9 Citrus LPT build recorded 316 worker test failures. Docker discovery failed explicitly in 303 results. Nine additional Cucumber scenarios failed to find resources set up by earlier container steps. Four Camel integration methods required a separate investigation of CLI execution and JUnit assumption handling.

## Placement and isolation

Keep the existing five-second placement policy. Declare the Docker requirement on the fixture classes and methods that actually need it. An opt-in GitHub Actions profile carries the requirement from pool configuration to authenticated registration. Existing pools can keep the Java 21 profile.

The trusted local Compose service can use its developer's engine and host gateway. A managed partition instead receives a disposable engine on a private network. Its test process can use the Docker API and fixture ports on loopback. The engine and fixtures contain no pool credentials. Populate a local registry from reviewed, digest-pinned dependencies before worker registration. Dispose of the engine, its containers and its volumes when the partition ends.

Running the fixtures on the Mac would preserve the old worker isolation but would not exercise Docker tests remotely. Sharing the supervisor's Docker socket would let tests control the runner. The operator selected a per-partition daemon so the affected suites can run remotely.

## Verification

Run two partitions concurrently with the same fixture name and published port. Each must see its own response, pull a reviewed image offline and leave no daemon behind. Check the existing 4,999 ms and 5,000 ms placement tests. Exercise the four Camel methods with the real CLI and distinguish a method assumption from a genuine test failure. Report worker identity, outcomes and rollout revision for the production verification. Keep staging and production results identifiable.
