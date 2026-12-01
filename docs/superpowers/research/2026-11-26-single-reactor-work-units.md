# Work units per partition in the single-reactor run

The [session waterfall](http://127.0.0.1:18765/ui/index.html#session/sess-f211c6c2-2e3/waterfall) contains **260 partitions** across **79 of 105 reactor modules**. The workers recorded starts for **1,951 work units** across **1,951 scheduled units**, counting each distinct work-unit key once per partition attempt. Maven reported 19,116 test executions. A single work unit can contain several tests.

## Module summary

Modules follow Maven reactor order. The comma-separated counts correspond to individual partitions in start-time order, with ties sorted by partition ID. Zero partitions means the session contains no distributed partition for that module. Peak counts the largest number of distinct units with tests simultaneously in progress **within one partition** of that module, using the coordinator’s recorded start and finish event order. Setup and teardown are outside this measure. A skipped outcome without a start contributes no executed unit.

| Module | Partitions | Units scheduled | Units started | Started units per partition | Highest observed peak |
|---|---:|---:|---:|---|---:|
| citrus | 0 | 0 | 0 | — | — |
| citrus-core-parent | 0 | 0 | 0 | — | — |
| citrus-api | 7 | 67 | 67 | 10, 9, 9, 9, 10, 10, 10 | 6 |
| citrus-base | 17 | 215 | 215 | 5, 14, 13, 14, 14, 14, 14, 14, 14, 14, 14, 14, 14, 14, 14, 14, 1 | 5 |
| citrus-utils | 0 | 0 | 0 | — | — |
| citrus-test-support | 0 | 0 | 0 | — | — |
| citrus-spring | 8 | 63 | 63 | 9, 8, 9, 8, 8, 10, 10, 1 | 5 |
| citrus-runtime | 0 | 0 | 0 | — | — |
| citrus-junit-jupiter | 3 | 22 | 22 | 6, 10, 6 | 1 |
| citrus-xml | 5 | 41 | 41 | 9, 10, 10, 10, 2 | 1 |
| citrus-yaml | 5 | 38 | 38 | 6, 10, 10, 10, 2 | 2 |
| citrus-validation | 0 | 0 | 0 | — | — |
| citrus-validation-hamcrest | 3 | 21 | 21 | 10, 4, 7 | 5 |
| citrus-validation-json | 6 | 45 | 45 | 8, 9, 8, 9, 6, 5 | 5 |
| citrus-validation-text | 2 | 6 | 6 | 4, 2 | 3 |
| citrus-groovy | 7 | 66 | 66 | 10, 10, 10, 10, 10, 8, 8 | 5 |
| citrus-connectors | 0 | 0 | 0 | — | — |
| citrus-sql | 4 | 26 | 26 | 8, 7, 5, 6 | 5 |
| citrus-validation-groovy | 2 | 11 | 11 | 7, 4 | 5 |
| citrus-validation-xml | 7 | 73 | 73 | 9, 9, 9, 10, 9, 9, 18 | 5 |
| citrus-endpoints | 0 | 0 | 0 | — | — |
| citrus-spring-integration | 4 | 32 | 32 | 9, 9, 9, 5 | 5 |
| citrus-jms | 6 | 52 | 52 | 9, 5, 8, 10, 10, 10 | 5 |
| citrus-validation-binary | 1 | 1 | 1 | 1 | 1 |
| citrus-http | 8 | 72 | 72 | 9, 9, 10, 9, 9, 9, 9, 8 | 4 |
| citrus-openapi | 5 | 40 | 40 | 7, 10, 10, 10, 3 | 5 |
| citrus-docker | 2 | 10 | 10 | 9, 1 | 5 |
| citrus-tools | 0 | 0 | 0 | — | — |
| citrus-test-distribution-protocol | 1 | 10 | 10 | 10 | 1 |
| citrus-jbang-connector | 2 | 11 | 11 | 4, 7 | 2 |
| citrus-kubernetes | 8 | 77 | 77 | 10, 10, 10, 10, 10, 10, 8, 9 | 4 |
| citrus-knative | 4 | 33 | 33 | 8, 7, 10, 8 | 4 |
| citrus-selenium | 6 | 50 | 50 | 10, 9, 10, 8, 9, 4 | 5 |
| citrus-playwright | 7 | 60 | 60 | 10, 10, 9, 9, 9, 10, 3 | 5 |
| citrus-agent-connector | 1 | 5 | 5 | 5 | 1 |
| citrus-testcontainers | 2 | 32 | 32 | 23, 9 | 4 |
| citrus-camel | 12 | 109 | 109 | 5, 10, 10, 10, 10, 10, 10, 10, 10, 10, 4, 10 | 5 |
| citrus-ssh | 3 | 14 | 14 | 5, 7, 2 | 4 |
| citrus-ftp | 4 | 30 | 30 | 7, 7, 8, 8 | 4 |
| citrus-graphql | 5 | 37 | 37 | 7, 8, 7, 9, 6 | 5 |
| citrus-grpc | 4 | 39 | 39 | 10, 10, 10, 9 | 5 |
| citrus-jmx | 2 | 11 | 11 | 7, 4 | 3 |
| citrus-kafka | 3 | 20 | 20 | 8, 8, 4 | 4 |
| citrus-mail | 3 | 20 | 20 | 6, 8, 6 | 4 |
| citrus-rmi | 2 | 13 | 13 | 8, 5 | 5 |
| citrus-websocket | 2 | 11 | 11 | 10, 1 | 5 |
| citrus-ws | 8 | 76 | 76 | 9, 9, 10, 10, 10, 10, 8, 10 | 5 |
| citrus-vertx | 2 | 11 | 11 | 9, 2 | 5 |
| citrus-zookeeper | 2 | 8 | 8 | 6, 2 | 4 |
| citrus-junit | 4 | 21 | 21 | 2, 5, 10, 4 | 1 |
| citrus-spring-boot-starter-test | 2 | 4 | 4 | 2, 2 | 1 |
| citrus-testng | 13 | 108 | 108 | 5, 10, 10, 10, 7, 10, 10, 10, 10, 10, 10, 1, 5 | 1 |
| citrus-quarkus-extension | 0 | 0 | 0 | — | — |
| citrus-quarkus | 0 | 0 | 0 | — | — |
| citrus-quarkus-deployment | 0 | 0 | 0 | — | — |
| citrus-quarkus-it | 1 | 1 | 1 | 1 | 1 |
| citrus-cucumber | 4 | 22 | 22 | 1, 10, 1, 10 | 1 |
| citrus-main | 2 | 5 | 5 | 4, 1 | 3 |
| citrus-test-api-generator | 0 | 0 | 0 | — | — |
| citrus-test-api-core | 1 | 2 | 2 | 2 | 1 |
| citrus-openapi-codegen | 7 | 60 | 60 | 4, 10, 10, 8, 9, 10, 9 | 1 |
| citrus-openapi-codegen-maven-plugin | 2 | 5 | 5 | 4, 1 | 1 |
| citrus-restdocs | 2 | 11 | 11 | 8, 3 | 4 |
| citrus-test-generator | 1 | 14 | 14 | 14 | 1 |
| citrus-docs-generator | 1 | 4 | 4 | 4 | 1 |
| citrus-validation-assertj | 3 | 20 | 20 | 5, 7, 8 | 5 |
| citrus-schema-generator | 1 | 2 | 2 | 2 | 1 |
| citrus-maven | 0 | 0 | 0 | — | — |
| citrus-maven-plugin | 1 | 4 | 4 | 4 | 4 |
| citrus-maven-plugin-integration | 1 | 3 | 3 | 3 | 1 |
| citrus-agent-maven-plugin | 0 | 0 | 0 | — | — |
| citrus-test-distribution-ui | 1 | 1 | 1 | 1 | 1 |
| citrus-test-distribution-coordinator | 1 | 6 | 6 | 6 | 1 |
| citrus-test-distribution-worker | 3 | 17 | 17 | 7, 9, 1 | 1 |
| citrus-test-distribution | 1 | 9 | 9 | 9 | 1 |
| citrus-test-distribution-maven-extension | 1 | 2 | 2 | 2 | 1 |
| citrus-cucumber-steps | 0 | 0 | 0 | — | — |
| citrus-cucumber-core | 1 | 1 | 1 | 1 | 1 |
| citrus-cucumber-http | 1 | 1 | 1 | 1 | 1 |
| citrus-cucumber-groovy | 1 | 1 | 1 | 1 | 1 |
| citrus-cucumber-camel | 1 | 1 | 1 | 1 | 1 |
| citrus-cucumber-jdbc | 1 | 1 | 1 | 1 | 1 |
| citrus-cucumber-jms | 2 | 4 | 4 | 3, 1 | 1 |
| citrus-cucumber-kafka | 1 | 1 | 1 | 1 | 1 |
| citrus-cucumber-kubernetes | 1 | 1 | 1 | 1 | 1 |
| citrus-cucumber-knative | 1 | 1 | 1 | 1 | 1 |
| citrus-cucumber-openapi | 1 | 1 | 1 | 1 | 1 |
| citrus-cucumber-playwright | 1 | 1 | 1 | 1 | 1 |
| citrus-cucumber-selenium | 2 | 2 | 2 | 1, 1 | 1 |
| citrus-cucumber-testcontainers | 2 | 2 | 2 | 1, 1 | 1 |
| citrus-cucumber-all | 0 | 0 | 0 | — | — |
| citrus-validation-yaml | 1 | 3 | 3 | 3 | 2 |
| citrus-jbang | 2 | 18 | 18 | 8, 10 | 4 |
| citrus-agent | 1 | 2 | 2 | 2 | 2 |
| citrus-archetypes | 0 | 0 | 0 | — | — |
| citrus-quickstart | 0 | 0 | 0 | — | — |
| citrus-quickstart-jms | 0 | 0 | 0 | — | — |
| citrus-quickstart-soap | 0 | 0 | 0 | — | — |
| citrus-mcp-server | 1 | 10 | 10 | 10 | 1 |
| citrus-metadata-processor | 1 | 1 | 1 | 1 | 1 |
| citrus-catalog | 0 | 0 | 0 | — | — |
| citrus-core | 0 | 0 | 0 | — | — |
| citrus-endpoint-catalog | 0 | 0 | 0 | — | — |
| citrus-bom | 0 | 0 | 0 | — | — |
| citrus-catalog-schema | 0 | 0 | 0 | — | — |

## Individual partitions

| Module | Partition ID | Attempt | Worker | Units scheduled | Distinct units started | Observed peak |
|---|---|---:|---|---:|---:|---:|
| citrus-api | part-d1163348-cd7 | 1 | worker-5 | 10 | 10 | 4 |
| citrus-api | part-cb4abb61-597 | 1 | worker-6 | 9 | 9 | 5 |
| citrus-api | part-8744493a-db7 | 1 | worker-7 | 9 | 9 | 4 |
| citrus-api | part-0c9f9336-03e | 1 | worker-2 | 9 | 9 | 5 |
| citrus-api | part-f666d1ed-8b6 | 1 | worker-1 | 10 | 10 | 5 |
| citrus-api | part-bf9d87dd-095 | 1 | worker-8 | 10 | 10 | 6 |
| citrus-api | part-6878bb77-e00 | 1 | worker-3 | 10 | 10 | 5 |
| citrus-base | part-9561d6bb-eb7 | 1 | worker-4 | 5 | 5 | 3 |
| citrus-base | part-7d75a405-5f8 | 1 | worker-5 | 14 | 14 | 5 |
| citrus-base | part-65043e50-2c3 | 1 | worker-6 | 13 | 13 | 3 |
| citrus-base | part-9e251bbd-2ff | 1 | worker-7 | 14 | 14 | 5 |
| citrus-base | part-c091d988-ba2 | 1 | worker-2 | 14 | 14 | 5 |
| citrus-base | part-990b552f-479 | 1 | worker-1 | 14 | 14 | 5 |
| citrus-base | part-acf118c2-b4d | 1 | worker-8 | 14 | 14 | 3 |
| citrus-base | part-a3113d46-020 | 1 | worker-3 | 14 | 14 | 5 |
| citrus-base | part-2304e705-7b9 | 1 | worker-8 | 14 | 14 | 4 |
| citrus-base | part-da55726d-1be | 1 | worker-1 | 14 | 14 | 5 |
| citrus-base | part-37812c01-1e9 | 1 | worker-3 | 14 | 14 | 5 |
| citrus-base | part-f559c9e6-ba0 | 1 | worker-7 | 14 | 14 | 5 |
| citrus-base | part-e3c8a3cf-062 | 1 | worker-4 | 14 | 14 | 4 |
| citrus-base | part-f15ac79a-025 | 1 | worker-6 | 14 | 14 | 5 |
| citrus-base | part-0753bffe-196 | 1 | worker-5 | 14 | 14 | 5 |
| citrus-base | part-eb5d67be-ef4 | 1 | worker-2 | 14 | 14 | 5 |
| citrus-base | part-489c1008-923 | 1 | worker-4 | 1 | 1 | 1 |
| citrus-spring | part-fa4669a6-d04 | 1 | worker-5 | 9 | 9 | 5 |
| citrus-spring | part-7a57a78a-a92 | 1 | worker-6 | 8 | 8 | 4 |
| citrus-spring | part-6fe891b2-92a | 1 | worker-7 | 9 | 9 | 5 |
| citrus-spring | part-bb30ccd1-e90 | 1 | worker-2 | 8 | 8 | 4 |
| citrus-spring | part-ff7382da-88c | 1 | worker-1 | 8 | 8 | 5 |
| citrus-spring | part-b5531e49-734 | 1 | worker-8 | 10 | 10 | 4 |
| citrus-spring | part-a9968cc4-d77 | 1 | worker-3 | 10 | 10 | 4 |
| citrus-spring | part-2cd19180-648 | 1 | worker-4 | 1 | 1 | 1 |
| citrus-junit-jupiter | part-c36f8188-d66 | 1 | worker-5 | 6 | 6 | 1 |
| citrus-junit-jupiter | part-abe1ae3c-56b | 1 | worker-6 | 10 | 10 | 1 |
| citrus-junit-jupiter | part-7f1cfe8c-077 | 1 | worker-7 | 6 | 6 | 1 |
| citrus-xml | part-bd4a7ed7-e81 | 1 | worker-2 | 9 | 9 | 1 |
| citrus-xml | part-b998615d-523 | 1 | worker-1 | 10 | 10 | 1 |
| citrus-xml | part-86886ae6-60a | 1 | worker-8 | 10 | 10 | 1 |
| citrus-xml | part-4c3f9a3e-33e | 1 | worker-3 | 10 | 10 | 1 |
| citrus-xml | part-e825695c-638 | 1 | worker-4 | 2 | 2 | 1 |
| citrus-yaml | part-2038ec95-8af | 1 | worker-5 | 6 | 6 | 1 |
| citrus-yaml | part-3c8e803a-d4c | 1 | worker-6 | 10 | 10 | 1 |
| citrus-yaml | part-fb1a99ad-592 | 1 | worker-7 | 10 | 10 | 1 |
| citrus-yaml | part-c0a2bfd7-410 | 1 | worker-2 | 10 | 10 | 1 |
| citrus-yaml | part-8e2f6c04-e38 | 1 | worker-1 | 2 | 2 | 2 |
| citrus-validation-hamcrest | part-bd218198-959 | 1 | worker-8 | 10 | 10 | 4 |
| citrus-validation-hamcrest | part-71f9cef2-01e | 1 | worker-3 | 4 | 4 | 4 |
| citrus-validation-hamcrest | part-12e6298a-a0d | 1 | worker-4 | 7 | 7 | 5 |
| citrus-validation-json | part-803bde23-bbf | 1 | worker-5 | 8 | 8 | 5 |
| citrus-validation-json | part-897d1e13-75e | 1 | worker-6 | 9 | 9 | 5 |
| citrus-validation-json | part-ffe78a53-a63 | 1 | worker-7 | 8 | 8 | 5 |
| citrus-validation-json | part-4e927021-b0d | 1 | worker-2 | 9 | 9 | 5 |
| citrus-validation-json | part-d8adc2cd-5d7 | 1 | worker-1 | 6 | 6 | 2 |
| citrus-validation-json | part-8c63d4f5-2d3 | 1 | worker-8 | 5 | 5 | 1 |
| citrus-validation-text | part-3f476792-400 | 1 | worker-3 | 4 | 4 | 3 |
| citrus-validation-text | part-c24fc82a-88b | 1 | worker-4 | 2 | 2 | 1 |
| citrus-groovy | part-b6c911cf-0df | 1 | worker-5 | 10 | 10 | 1 |
| citrus-groovy | part-104c069b-1cd | 1 | worker-6 | 10 | 10 | 2 |
| citrus-groovy | part-44161d27-6a3 | 1 | worker-7 | 10 | 10 | 2 |
| citrus-groovy | part-e6990ba6-855 | 1 | worker-2 | 10 | 10 | 2 |
| citrus-groovy | part-eab452ee-736 | 1 | worker-1 | 10 | 10 | 2 |
| citrus-groovy | part-fcfb2c9e-d0f | 1 | worker-8 | 8 | 8 | 5 |
| citrus-groovy | part-0655f1f7-b07 | 1 | worker-3 | 8 | 8 | 5 |
| citrus-sql | part-1ab628d6-761 | 1 | worker-4 | 8 | 8 | 5 |
| citrus-sql | part-8334f968-efa | 1 | worker-5 | 7 | 7 | 2 |
| citrus-sql | part-412e9f6d-eda | 1 | worker-6 | 5 | 5 | 1 |
| citrus-sql | part-6b86aa85-e72 | 1 | worker-7 | 6 | 6 | 1 |
| citrus-validation-groovy | part-87baa6c5-cbb | 1 | worker-2 | 7 | 7 | 5 |
| citrus-validation-groovy | part-9a565725-aba | 1 | worker-1 | 4 | 4 | 1 |
| citrus-validation-xml | part-d79cf9b2-30b | 1 | worker-8 | 9 | 9 | 5 |
| citrus-validation-xml | part-0790934b-b8e | 1 | worker-3 | 9 | 9 | 5 |
| citrus-validation-xml | part-0cee642b-6c3 | 1 | worker-4 | 9 | 9 | 5 |
| citrus-validation-xml | part-182fd222-180 | 1 | worker-5 | 10 | 10 | 5 |
| citrus-validation-xml | part-75e8b355-7f0 | 1 | worker-6 | 9 | 9 | 5 |
| citrus-validation-xml | part-c02da402-98f | 1 | worker-7 | 9 | 9 | 5 |
| citrus-validation-xml | part-82b54ff7-812 | 1 | worker-2 | 18 | 18 | 1 |
| citrus-spring-integration | part-df1c63bc-4d2 | 1 | worker-1 | 9 | 9 | 5 |
| citrus-spring-integration | part-f49cc36a-3f6 | 1 | worker-8 | 9 | 9 | 5 |
| citrus-spring-integration | part-2c574a73-b28 | 1 | worker-3 | 9 | 9 | 5 |
| citrus-spring-integration | part-2643ae58-0ee | 1 | worker-4 | 5 | 5 | 3 |
| citrus-jms | part-502af78d-8d1 | 1 | worker-5 | 9 | 9 | 5 |
| citrus-jms | part-aa4fc470-8f7 | 1 | worker-6 | 5 | 5 | 2 |
| citrus-jms | part-d4fc8436-307 | 1 | worker-7 | 8 | 8 | 4 |
| citrus-jms | part-d3ca037d-189 | 1 | worker-2 | 10 | 10 | 1 |
| citrus-jms | part-7bd0355f-8c3 | 1 | worker-1 | 10 | 10 | 1 |
| citrus-jms | part-51e44722-275 | 1 | worker-8 | 10 | 10 | 1 |
| citrus-validation-binary | part-05123692-a0e | 1 | worker-3 | 1 | 1 | 1 |
| citrus-http | part-bd9b2282-343 | 1 | worker-4 | 9 | 9 | 4 |
| citrus-http | part-48b1ec04-1f2 | 1 | worker-5 | 9 | 9 | 4 |
| citrus-http | part-158dee90-474 | 1 | worker-6 | 10 | 10 | 4 |
| citrus-http | part-a632392d-952 | 1 | worker-7 | 9 | 9 | 3 |
| citrus-http | part-7e9485c0-c0d | 1 | worker-2 | 9 | 9 | 4 |
| citrus-http | part-d2387748-643 | 1 | worker-1 | 9 | 9 | 1 |
| citrus-http | part-178e7df0-240 | 1 | worker-8 | 9 | 9 | 1 |
| citrus-http | part-0dccbcda-9ab | 1 | worker-3 | 8 | 8 | 1 |
| citrus-openapi | part-3207ba39-ee2 | 1 | worker-4 | 7 | 7 | 5 |
| citrus-openapi | part-d444070c-95a | 1 | worker-5 | 10 | 10 | 5 |
| citrus-openapi | part-d7f1e8da-b21 | 1 | worker-6 | 10 | 10 | 5 |
| citrus-openapi | part-67e3a32d-1e9 | 1 | worker-7 | 10 | 10 | 5 |
| citrus-openapi | part-5f5354f1-4a3 | 1 | worker-2 | 3 | 3 | 1 |
| citrus-docker | part-c0ac58f5-ef4 | 1 | worker-1 | 9 | 9 | 5 |
| citrus-docker | part-16bc720c-b61 | 1 | worker-8 | 1 | 1 | 1 |
| citrus-test-distribution-protocol | part-c3084ba4-a48 | 1 | worker-3 | 10 | 10 | 1 |
| citrus-jbang-connector | part-15c37920-6f0 | 1 | worker-4 | 4 | 4 | 1 |
| citrus-jbang-connector | part-e1d8f016-faf | 1 | worker-5 | 7 | 7 | 2 |
| citrus-kubernetes | part-c4ce4321-b3e | 1 | worker-6 | 10 | 10 | 1 |
| citrus-kubernetes | part-eb36102e-749 | 1 | worker-7 | 10 | 10 | 4 |
| citrus-kubernetes | part-9c68131f-f8d | 1 | worker-2 | 10 | 10 | 3 |
| citrus-kubernetes | part-0d4f8a30-b04 | 1 | worker-1 | 10 | 10 | 1 |
| citrus-kubernetes | part-3fdc706e-531 | 1 | worker-8 | 10 | 10 | 2 |
| citrus-kubernetes | part-a0024c8e-56f | 1 | worker-3 | 10 | 10 | 2 |
| citrus-kubernetes | part-9c473dae-9a0 | 1 | worker-4 | 8 | 8 | 1 |
| citrus-kubernetes | part-356e89a2-21d | 1 | worker-5 | 9 | 9 | 1 |
| citrus-knative | part-44686223-522 | 1 | worker-6 | 8 | 8 | 4 |
| citrus-knative | part-23f76500-574 | 1 | worker-7 | 7 | 7 | 4 |
| citrus-knative | part-aac83fd3-6b5 | 1 | worker-2 | 10 | 10 | 3 |
| citrus-knative | part-28f2d6b4-934 | 1 | worker-1 | 8 | 8 | 1 |
| citrus-selenium | part-3a2d803f-64a | 1 | worker-8 | 10 | 10 | 5 |
| citrus-selenium | part-4b408950-d3d | 1 | worker-3 | 9 | 9 | 5 |
| citrus-selenium | part-fdcbbd71-a7e | 1 | worker-4 | 10 | 10 | 4 |
| citrus-selenium | part-0e70a064-289 | 1 | worker-5 | 8 | 8 | 5 |
| citrus-selenium | part-0452330c-005 | 1 | worker-6 | 9 | 9 | 5 |
| citrus-selenium | part-bec47858-0b4 | 1 | worker-7 | 4 | 4 | 1 |
| citrus-playwright | part-90831d54-1a4 | 1 | worker-2 | 10 | 10 | 5 |
| citrus-playwright | part-ba9538e4-738 | 1 | worker-1 | 10 | 10 | 5 |
| citrus-playwright | part-83401388-5b0 | 1 | worker-8 | 9 | 9 | 5 |
| citrus-playwright | part-de9c48a1-a14 | 1 | worker-3 | 9 | 9 | 5 |
| citrus-playwright | part-b3c4f2fc-8a0 | 1 | worker-4 | 9 | 9 | 5 |
| citrus-playwright | part-dd69bfe3-fba | 1 | worker-5 | 10 | 10 | 5 |
| citrus-playwright | part-d6a58754-794 | 1 | worker-6 | 3 | 3 | 1 |
| citrus-agent-connector | part-fc261ccd-913 | 1 | worker-7 | 5 | 5 | 1 |
| citrus-testcontainers | part-add2d943-421 | 1 | worker-2 | 23 | 23 | 4 |
| citrus-testcontainers | part-639f0e72-9f3 | 1 | worker-1 | 9 | 9 | 1 |
| citrus-camel | part-16754cff-e4c | 1 | worker-8 | 5 | 5 | 1 |
| citrus-camel | part-c9d7012c-2fb | 1 | worker-3 | 10 | 10 | 1 |
| citrus-camel | part-b4fb45e4-714 | 1 | worker-4 | 10 | 10 | 2 |
| citrus-camel | part-b187682a-940 | 1 | worker-5 | 10 | 10 | 1 |
| citrus-camel | part-77c749b3-663 | 1 | worker-6 | 10 | 10 | 3 |
| citrus-camel | part-9c4cfab2-b53 | 1 | worker-7 | 10 | 10 | 4 |
| citrus-camel | part-16fa3412-f3b | 1 | worker-2 | 10 | 10 | 5 |
| citrus-camel | part-eb092ae7-30b | 1 | worker-1 | 10 | 10 | 4 |
| citrus-camel | part-6ad1d497-631 | 1 | worker-8 | 10 | 10 | 5 |
| citrus-camel | part-a332e77e-0a6 | 1 | worker-1 | 10 | 10 | 5 |
| citrus-camel | part-05f49b80-488 | 1 | worker-8 | 4 | 4 | 1 |
| citrus-camel | part-c256745d-5bf | 1 | worker-3 | 10 | 10 | 5 |
| citrus-ssh | part-f0bd702e-a23 | 1 | worker-4 | 5 | 5 | 4 |
| citrus-ssh | part-ee5a3787-660 | 1 | worker-5 | 7 | 7 | 4 |
| citrus-ssh | part-c43803c9-5a3 | 1 | worker-6 | 2 | 2 | 1 |
| citrus-ftp | part-efafea10-154 | 1 | worker-7 | 7 | 7 | 4 |
| citrus-ftp | part-bac2570f-421 | 1 | worker-2 | 7 | 7 | 4 |
| citrus-ftp | part-d5518a34-423 | 1 | worker-1 | 8 | 8 | 3 |
| citrus-ftp | part-a9d281d6-f5d | 1 | worker-8 | 8 | 8 | 2 |
| citrus-graphql | part-97c65b18-6bd | 1 | worker-3 | 7 | 7 | 5 |
| citrus-graphql | part-43db146f-544 | 1 | worker-4 | 8 | 8 | 3 |
| citrus-graphql | part-e6aa1c43-6d6 | 1 | worker-5 | 7 | 7 | 5 |
| citrus-graphql | part-80bb9771-281 | 1 | worker-6 | 9 | 9 | 1 |
| citrus-graphql | part-0bbe7e47-741 | 1 | worker-7 | 6 | 6 | 1 |
| citrus-grpc | part-c482e8bb-346 | 1 | worker-2 | 10 | 10 | 4 |
| citrus-grpc | part-3a9e4327-c28 | 1 | worker-1 | 10 | 10 | 5 |
| citrus-grpc | part-db0f279f-365 | 1 | worker-8 | 10 | 10 | 5 |
| citrus-grpc | part-d7cfb273-111 | 1 | worker-3 | 9 | 9 | 5 |
| citrus-jmx | part-259c0281-1d4 | 1 | worker-4 | 7 | 7 | 3 |
| citrus-jmx | part-3be675e5-1ff | 1 | worker-5 | 4 | 4 | 2 |
| citrus-kafka | part-3c16e8f5-9b1 | 1 | worker-6 | 8 | 8 | 4 |
| citrus-kafka | part-2ae0254f-654 | 1 | worker-7 | 8 | 8 | 4 |
| citrus-kafka | part-409efb96-3d8 | 1 | worker-2 | 4 | 4 | 1 |
| citrus-mail | part-04c1d07b-841 | 1 | worker-1 | 6 | 6 | 4 |
| citrus-mail | part-c081bb31-6a9 | 1 | worker-8 | 8 | 8 | 4 |
| citrus-mail | part-df78097b-f36 | 1 | worker-3 | 6 | 6 | 1 |
| citrus-rmi | part-535e194c-8d0 | 1 | worker-4 | 8 | 8 | 5 |
| citrus-rmi | part-0a28022c-bb1 | 1 | worker-5 | 5 | 5 | 5 |
| citrus-websocket | part-7a2a72ae-144 | 1 | worker-6 | 10 | 10 | 5 |
| citrus-websocket | part-d7f1036d-fb2 | 1 | worker-7 | 1 | 1 | 1 |
| citrus-ws | part-c53143bc-557 | 1 | worker-2 | 9 | 9 | 4 |
| citrus-ws | part-698f35d3-2d7 | 1 | worker-1 | 9 | 9 | 4 |
| citrus-ws | part-42375228-0c7 | 1 | worker-8 | 10 | 10 | 3 |
| citrus-ws | part-07caf0ef-d2c | 1 | worker-3 | 10 | 10 | 3 |
| citrus-ws | part-2419f467-fae | 1 | worker-4 | 10 | 10 | 5 |
| citrus-ws | part-8af7547a-564 | 1 | worker-5 | 10 | 10 | 1 |
| citrus-ws | part-3d6c7ad9-186 | 1 | worker-6 | 8 | 8 | 1 |
| citrus-ws | part-4e03311e-061 | 1 | worker-7 | 10 | 10 | 1 |
| citrus-vertx | part-3d7a61a6-b98 | 1 | worker-2 | 9 | 9 | 5 |
| citrus-vertx | part-5fca2592-5e0 | 1 | worker-1 | 2 | 2 | 2 |
| citrus-zookeeper | part-bcefb6ad-f69 | 1 | worker-8 | 6 | 6 | 4 |
| citrus-zookeeper | part-989fa23a-597 | 1 | worker-3 | 2 | 2 | 1 |
| citrus-junit | part-7555b2bb-680 | 1 | worker-4 | 2 | 2 | 1 |
| citrus-junit | part-5e43e419-b4e | 1 | worker-5 | 5 | 5 | 1 |
| citrus-junit | part-b15a64a7-783 | 1 | worker-6 | 10 | 10 | 1 |
| citrus-junit | part-adc625c6-1a0 | 1 | worker-7 | 4 | 4 | 1 |
| citrus-spring-boot-starter-test | part-b52889b6-d5a | 1 | worker-2 | 2 | 2 | 1 |
| citrus-spring-boot-starter-test | part-df35de0a-6ce | 1 | worker-1 | 2 | 2 | 1 |
| citrus-testng | part-e6a17116-d79 | 1 | worker-8 | 5 | 5 | 1 |
| citrus-testng | part-00cff907-4ad | 1 | worker-3 | 10 | 10 | 1 |
| citrus-testng | part-46f3c1bb-cfe | 1 | worker-4 | 10 | 10 | 1 |
| citrus-testng | part-ea22fcfa-5ff | 1 | worker-5 | 10 | 10 | 1 |
| citrus-testng | part-61898e6a-4a3 | 1 | worker-6 | 7 | 7 | 1 |
| citrus-testng | part-701aa8f6-2b5 | 1 | worker-7 | 10 | 10 | 1 |
| citrus-testng | part-03a9e355-4aa | 1 | worker-2 | 10 | 10 | 1 |
| citrus-testng | part-45250608-a14 | 1 | worker-1 | 10 | 10 | 1 |
| citrus-testng | part-f44c667b-0a6 | 1 | worker-8 | 10 | 10 | 1 |
| citrus-testng | part-b87a3fb4-125 | 1 | worker-3 | 10 | 10 | 1 |
| citrus-testng | part-dd3cb479-378 | 1 | worker-4 | 10 | 10 | 1 |
| citrus-testng | part-67ef2fed-3ea | 1 | worker-5 | 1 | 1 | 1 |
| citrus-testng | part-3c4c4ea0-d0d | 1 | worker-6 | 5 | 5 | 1 |
| citrus-quarkus-it | part-a777e42d-80e | 1 | worker-7 | 1 | 1 | 1 |
| citrus-cucumber | part-2200a191-aad | 1 | worker-2 | 1 | 1 | 1 |
| citrus-cucumber | part-4abdc931-dbf | 1 | worker-1 | 10 | 10 | 1 |
| citrus-cucumber | part-011e3fdd-2a7 | 1 | worker-8 | 1 | 1 | 1 |
| citrus-cucumber | part-2ddef5c9-05d | 1 | worker-3 | 10 | 10 | 1 |
| citrus-main | part-64d9aa43-e3f | 1 | worker-4 | 4 | 4 | 3 |
| citrus-main | part-90fdcb99-811 | 1 | worker-5 | 1 | 1 | 1 |
| citrus-test-api-core | part-f82e57f5-c4f | 1 | worker-6 | 2 | 2 | 1 |
| citrus-openapi-codegen | part-000c1036-5f6 | 1 | worker-7 | 4 | 4 | 1 |
| citrus-openapi-codegen | part-f94b1a7c-704 | 1 | worker-2 | 10 | 10 | 1 |
| citrus-openapi-codegen | part-e29eb695-541 | 1 | worker-1 | 10 | 10 | 1 |
| citrus-openapi-codegen | part-2191e45b-237 | 1 | worker-8 | 8 | 8 | 1 |
| citrus-openapi-codegen | part-a7bc9248-47a | 1 | worker-3 | 9 | 9 | 1 |
| citrus-openapi-codegen | part-e268836f-dff | 1 | worker-4 | 10 | 10 | 1 |
| citrus-openapi-codegen | part-71bee3fa-135 | 1 | worker-5 | 9 | 9 | 1 |
| citrus-openapi-codegen-maven-plugin | part-ee14525e-e26 | 1 | worker-6 | 4 | 4 | 1 |
| citrus-openapi-codegen-maven-plugin | part-de6ce5ae-43a | 1 | worker-7 | 1 | 1 | 1 |
| citrus-restdocs | part-9ff1b411-9f0 | 1 | worker-2 | 8 | 8 | 4 |
| citrus-restdocs | part-b8adf60f-1c5 | 1 | worker-1 | 3 | 3 | 1 |
| citrus-test-generator | part-471684d0-38f | 1 | worker-8 | 14 | 14 | 1 |
| citrus-docs-generator | part-092569a2-7bb | 1 | worker-3 | 4 | 4 | 1 |
| citrus-validation-assertj | part-55a9bed5-048 | 1 | worker-4 | 5 | 5 | 5 |
| citrus-validation-assertj | part-b753acec-1bb | 1 | worker-5 | 7 | 7 | 4 |
| citrus-validation-assertj | part-254f0064-354 | 1 | worker-6 | 8 | 8 | 5 |
| citrus-schema-generator | part-2bfbc8ff-79b | 1 | worker-7 | 2 | 2 | 1 |
| citrus-maven-plugin | part-29337114-70d | 1 | worker-2 | 4 | 4 | 4 |
| citrus-maven-plugin-integration | part-4a2e4e34-ab4 | 1 | worker-1 | 3 | 3 | 1 |
| citrus-test-distribution-ui | part-5bd340fc-0ae | 1 | worker-8 | 1 | 1 | 1 |
| citrus-test-distribution-coordinator | part-3272f4bb-2e7 | 1 | worker-3 | 6 | 6 | 1 |
| citrus-test-distribution-worker | part-a2c5d0d7-dca | 1 | worker-4 | 7 | 7 | 1 |
| citrus-test-distribution-worker | part-e048e345-576 | 1 | worker-5 | 9 | 9 | 1 |
| citrus-test-distribution-worker | part-f9a615ab-879 | 1 | worker-6 | 1 | 1 | 1 |
| citrus-test-distribution | part-9bb01b0a-f2d | 1 | worker-7 | 9 | 9 | 1 |
| citrus-test-distribution-maven-extension | part-4b175189-875 | 1 | worker-2 | 2 | 2 | 1 |
| citrus-cucumber-core | part-29fc62e7-ff2 | 1 | worker-1 | 1 | 1 | 1 |
| citrus-cucumber-http | part-3865884d-d29 | 1 | worker-8 | 1 | 1 | 1 |
| citrus-cucumber-groovy | part-bcfb0243-d9b | 1 | worker-3 | 1 | 1 | 1 |
| citrus-cucumber-camel | part-821d7fe4-d57 | 1 | worker-4 | 1 | 1 | 1 |
| citrus-cucumber-jdbc | part-15a4efd6-d33 | 1 | worker-5 | 1 | 1 | 1 |
| citrus-cucumber-jms | part-c1058654-d22 | 1 | worker-6 | 3 | 3 | 1 |
| citrus-cucumber-jms | part-aac55369-70b | 1 | worker-7 | 1 | 1 | 1 |
| citrus-cucumber-kafka | part-2b568afb-a45 | 1 | worker-2 | 1 | 1 | 1 |
| citrus-cucumber-kubernetes | part-632f8960-239 | 1 | worker-1 | 1 | 1 | 1 |
| citrus-cucumber-knative | part-19b11e81-740 | 1 | worker-8 | 1 | 1 | 1 |
| citrus-cucumber-openapi | part-0d15526d-b3f | 1 | worker-3 | 1 | 1 | 1 |
| citrus-cucumber-playwright | part-ebbb29c3-66c | 1 | worker-4 | 1 | 1 | 1 |
| citrus-cucumber-selenium | part-63cb0c37-d61 | 1 | worker-5 | 1 | 1 | 1 |
| citrus-cucumber-selenium | part-4f026dc4-95a | 1 | worker-6 | 1 | 1 | 1 |
| citrus-cucumber-testcontainers | part-24d4661e-800 | 1 | worker-7 | 1 | 1 | 1 |
| citrus-cucumber-testcontainers | part-26589b12-dfa | 1 | worker-2 | 1 | 1 | 1 |
| citrus-validation-yaml | part-aa4715fc-ef3 | 1 | worker-1 | 3 | 3 | 2 |
| citrus-jbang | part-0b319434-c00 | 1 | worker-8 | 8 | 8 | 4 |
| citrus-jbang | part-236adf46-18a | 1 | worker-3 | 10 | 10 | 4 |
| citrus-agent | part-51c165dd-c8b | 1 | worker-4 | 2 | 2 | 2 |
| citrus-mcp-server | part-2ad4e6fc-a6d | 1 | worker-5 | 10 | 10 | 1 |
| citrus-metadata-processor | part-3dd83c05-fe2 | 1 | worker-6 | 1 | 1 | 1 |
