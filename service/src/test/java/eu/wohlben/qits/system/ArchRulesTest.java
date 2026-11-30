package eu.wohlben.qits.system;

import com.tngtech.archunit.core.importer.ImportOption;
import com.tngtech.archunit.junit.AnalyzeClasses;
import com.tngtech.archunit.junit.ArchTest;
import com.tngtech.archunit.junit.ArchTests;
import eu.wohlben.qits.archrules.IdRules;

/**
 * The platform's shared ArchUnit rules over this repository's classes (qits-2910): refuses {@code
 * UUID.randomUUID()} outside a method annotated {@code @RandomUuid}, since new ids are minted
 * UUIDv7 with {@code Ids.newId()}. {@code eu.wohlben.qits.system} covers both {@code system/}
 * (this service's own classes) and {@code targets/} ({@code eu.wohlben.qits.system.targets}, a
 * sub-package), which is this module's test classpath only — neither of those modules can see the
 * other, so the test lives here where both are compile-time dependencies.
 */
@AnalyzeClasses(
    packages = "eu.wohlben.qits.system",
    importOptions = ImportOption.DoNotIncludeTests.class)
class ArchRulesTest {

  @ArchTest static final ArchTests IDS = ArchTests.in(IdRules.class);
}
