package dev.tribeknows.engine.generate

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class ProjectApiTest {
    private val api = ProjectApi().apply {
        source(
            "src/main/java/com/example/pets/model/PetType.java",
            """
            package com.example.pets.model;

            import jakarta.persistence.Entity;

            @Entity
            public class PetType {
                private Integer id;
                private String name;
                public Integer getId() { return id; }
                public String getName() { return name; }
                public void setName(String name) { this.name = name; }
            }
            """,
        )
        source(
            "src/main/java/com/example/pets/model/Owner.java",
            """
            package com.example.pets.model;

            public class Owner {
                private Integer id;
                private String firstName;
                public Integer getId() { return id; }
                public String getFirstName() { return firstName; }
                public void setFirstName(String firstName) { this.firstName = firstName; }
                public void addPet(Pet pet, boolean primary) { }
            }
            """,
        )
        source(
            "src/main/java/com/example/pets/model/BaseEntity.java",
            """
            package com.example.pets.model;

            public abstract class BaseEntity {
                protected Integer id;
                public void setId(Integer id) { this.id = id; }
            }
            """,
        )
        source(
            "src/main/java/com/example/pets/model/Vet.java",
            """
            package com.example.pets.model;

            public class Vet extends BaseEntity {
                public Vet(String name) { }
                public Vet() { }
            }
            """,
        )
        source(
            "src/main/java/com/example/pets/model/OwnerRepository.java",
            """
            package com.example.pets.model;

            import org.springframework.data.jpa.repository.JpaRepository;

            public interface OwnerRepository extends JpaRepository<Owner, Integer> {
            }
            """,
        )
        source(
            "src/main/java/com/example/pets/model/Status.java",
            """
            package com.example.pets.model;

            public enum Status { ACTIVE, CLOSED }
            """,
        )
        source(
            "src/main/java/com/example/pets/model/Pet.java",
            """
            package com.example.pets.model;

            import lombok.Getter;
            import lombok.Setter;

            @Getter
            @Setter
            public class Pet {
                private Integer id;
            }
            """,
        )
        source(
            "src/main/java/com/example/pets/api/OwnerDetails.java",
            """
            package com.example.pets.api;

            import java.util.List;

            public record OwnerDetails(int id, String firstName, List<String> pets) {
                public static final class OwnerDetailsBuilder {
                    private int id;
                    private OwnerDetailsBuilder() { }
                    public static OwnerDetailsBuilder anOwnerDetails() { return new OwnerDetailsBuilder(); }
                    public OwnerDetailsBuilder id(int id) { this.id = id; return this; }
                    public OwnerDetails build() { return new OwnerDetails(id, null, List.of()); }
                }
            }
            """,
        )
    }

    private fun ProjectApi.source(path: String, code: String) = addGenerated(path, code.trimIndent())

    private val test = """
        package com.example.pets.model;

        import com.example.pets.api.OwnerDetails;
        import java.util.List;

        class GeneratedTest {
            OwnerRepository repository;

            void wrong() {
                PetType type = new PetType("dog");
                Owner owner = new Owner();
                owner.setId(1);
                owner.addPet(null);
                OwnerDetails details = OwnerDetails.builder().id(1).build();
            }

            void right() {
                PetType type = new PetType();
                type.setName("dog");
                Owner owner = new Owner();
                owner.setFirstName("John");
                owner.addPet(null, true);
                String text = "owner.setId(1) в строке не считается";
                // owner.setLastName("Doe") в комментарии тоже
                Vet vet = new Vet("Jane");
                vet.setId(1);
                repository.findById(1);
                Pet pet = new Pet();
                pet.setId(1);
                OwnerDetails details = OwnerDetails.OwnerDetailsBuilder.anOwnerDetails().id(1).build();
                OwnerDetails direct = new OwnerDetails(1, "John", List.of());
                details.firstName();
                Status status = Status.valueOf("ACTIVE");
                status.name();
                Runnable r = new Runnable() { public void run() { } };
            }
        }
    """.trimIndent()

    @Test
    fun `calls of constructors and methods the project classes do not have are reported`() {
        val problems = api.check("src/test/java/com/example/pets/model/GeneratedTest.java", test)
        assertEquals(4, problems.size, problems.joinToString("\n"))
        assertTrue(problems[0].startsWith("строка 10: у `PetType` нет конструктора с 1 аргументом. Есть: `PetType()`"), problems[0])
        assertTrue(problems.any { it.startsWith("строка 14: у `OwnerDetails` нет метода `builder`") && it.contains("`OwnerDetails.OwnerDetailsBuilder.anOwnerDetails()`") }, problems.joinToString("\n"))
        assertTrue(problems.any { it.startsWith("строка 12: у `Owner` нет метода `setId`. Есть: ") && it.contains("`void setFirstName(String firstName)`") }, problems.joinToString("\n"))
        assertTrue(problems.any { it.startsWith("строка 13: `Owner.addPet` не принимает 1 аргументом") }, problems.joinToString("\n"))
    }

    @Test
    fun `kotlin files and other languages are not checked`() {
        assertEquals(emptyList(), api.check("src/test/kotlin/OwnerTest.kt", "fun t() { Owner().setId(1) }"))
    }

    @Test
    fun `real api of classes named in problems is described for the fix round`() {
        val text = api.describeMentioned(
            listOf(
                "строка 12: cannot find symbol (symbol: method setId(int); location: variable owner of type com.example.pets.model.Owner)",
                "строка 14: у `OwnerDetails` нет метода `builder`",
            ),
            test,
        )
        assertTrue(text.contains("`Owner` (class com.example.pets.model.Owner)"), text)
        assertTrue(text.contains("конструкторы: Owner()"), text)
        assertTrue(text.contains("void setFirstName(String firstName)"), text)
        assertTrue(text.contains("конструкторы: OwnerDetails(int id, String firstName, List<String> pets)"), text)
        assertTrue(text.contains("вложенный `OwnerDetails.OwnerDetailsBuilder`: ") && text.contains("static OwnerDetailsBuilder anOwnerDetails()"), text)
    }

    @Test
    fun `blanking keeps offsets and line numbers`() {
        val code = "a(\"x, y\");\n// c(1)\nb('\\'')"
        val blank = ProjectApi.blank(code)
        assertEquals(code.length, blank.length)
        assertEquals(code.count { it == '\n' }, blank.count { it == '\n' })
        assertTrue(!blank.contains("x, y") && !blank.contains("c(1)"), blank)
    }

}

/** Ложные срабатывания на настоящем коде: тесты PetClinic компилируются, значит, проверка не должна найти в них ничего. */
class PetClinicApiTest {
    private val root = java.nio.file.Path.of(System.getProperty("tribe.testdata"), "external", "spring-petclinic-microservices")

    @Test
    fun `real tests of petclinic services have no api problems`() {
        org.junit.jupiter.api.Assumptions.assumeTrue(java.nio.file.Files.isDirectory(root), "PetClinic не скачан")
        val found = java.nio.file.Files.list(root).use { dirs -> dirs.filter { java.nio.file.Files.isDirectory(it.resolve("src")) }.toList() }.flatMap { module ->
            val scan = dev.tribeknows.engine.analysis.FactsCollector.scan(
                dev.tribeknows.protocol.Service("s", "p", module.fileName.toString(), module.toRealPath().toString(), dev.tribeknows.protocol.ServiceKind.MODULE, 0),
            )
            val api = ProjectApi.of(scan)
            scan.code.filter { it.isTest }.flatMap { f -> api.check(f.relative, f.text).map { "${module.fileName}/${f.relative}: $it" } }
        }
        assertEquals(emptyList(), found, found.joinToString("\n"))
    }
}
