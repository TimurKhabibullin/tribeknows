# 0011. Links between services

## Question

How can the core propose links between a project's services from code alone (FR-5.1), let the user confirm or edit them (FR-5.2), and widen search for one service to its neighbours without drowning its own results (FR-5.3, FR-5.4)?

## Decision

**Extractors without a model.** A link is "service A uses service B". The core reads each service's main code and Spring configuration (tests are skipped: they often point to stubs) and collects signals of two kinds: *uses* and *serves*.

| Kind | Uses | Serves |
|---|---|---|
| HTTP | `@FeignClient(name = "x")`; an address with a host and no dots: `http://vets-service/`, `lb://customers-service`, `*.svc.cluster.local`; `discoveryClient.getInstances("x")`, `loadBalancer.choose("x")` | the service's names |
| Kafka | `kafkaTemplate.send("topic")`, a constant or a `${placeholder}`; Spring Cloud Stream `…-out-0.destination` | `@KafkaListener(topics = …)`; `…-in-0.destination` |
| RabbitMQ | string arguments of `convertAndSend` except the message | strings in `@RabbitListener`: queues, exchanges, routing keys |
| gRPC | `XGrpc.newBlockingStub(…)` | `extends XGrpc.XImplBase` |
| OpenAPI | a spec with the same `info.title` whose paths the service does not implement | a spec whose paths the service's controllers implement |
| Library | a build dependency `group:artifact` | the service's own Maven or Gradle coordinates |

A service's names are its registry name, its folder, `spring.application.name` and its artifact id. An address matches a name exactly, or the name ends with `-address` (`spring-petclinic-vets-service` for `vets-service`) — only if exactly one service matches. Placeholders are resolved from the service's own `application*.yml` and `bootstrap*`, with the default after the colon as a fallback. For messaging, one send produces one link even if both the exchange and the routing key match.

**Statuses and storage.** A found link is *proposed* and keeps up to five places in the code where it was found, from both sides. The user confirms, rejects, edits or adds links. Discovery runs on its own a few seconds after services are registered or removed (one pass for a batch), on every core start and on request. A new discovery keeps decisions: confirmed stays confirmed, rejected is not proposed again, a found link whose kind or description the user edited is not proposed again under its old description, and proposed links that disappeared from the code are removed. Confirmed outgoing links go to the source service's `.tribe/service.yaml` if the service has one, so they survive a reinstall: on discovery the core first imports links from all `service.yaml` files of the project. The file is shared through git, so entries about services that are not registered locally stay in it. An imported description is cut to 200 characters without control characters: it goes to MCP and to tables in the IDE. `pom.xml` is parsed with DOCTYPE forbidden, so external entities cannot read local files.

**Search.** For a service, search covers the service itself (weight 1.0), the project's shared documents (0.9), services with confirmed links in either direction (0.8) and with proposed links (0.7). Rejected links are ignored. Fragments from other services carry the service name, which the answer prompt and the plugin show. The chat scope list has, for a service with links, "service and linked services" and "this service only"; "whole project" stays as before. MCP `search_knowledge` uses the same default, and `list_services` lists the links.

## Check on a real project

Spring PetClinic Microservices, eight services registered as modules, no configuration:

| From | To | How |
|---|---|---|
| api-gateway | customers-service, visits-service, vets-service, genai-service | `uri: lb://…` gateway routes, `http://visits-service/` in `VisitsServiceClient` |
| genai-service | vets-service | `http://vets-service/` in `VectorStoreController` |
| genai-service | customers-service | `discoveryClient.getInstances("customers-service")` |
| seven services | config-server | `configserver:http://config-server:8888` |

13 links, no false ones. The first version missed `genai-service → customers-service`: the address comes from the discovery client — this pattern was added. Registering the eight services and discovering their links takes 0.1 s.

The acceptance test of the stage (`LinkServiceTest`): `orders` calls `payments` through Feign; the question "how to refund a payment, which Idempotency-Key header" asked for `orders` returns the `payments` controller first, labelled `payments`; with "this service only" there are no `payments` fragments.

## Not verified

- Kotlin DSL clients (`webClient.get().uri("http://…")` works, Ktor clients do not), Spring Cloud Stream with functional bindings in Java code.
- Addresses only in environment variables or Helm charts are not found: the extractor reads only the service's own files.
- Weights 0.8 and 0.7 are chosen, not measured: the eval bench has no multi-service questions yet.
