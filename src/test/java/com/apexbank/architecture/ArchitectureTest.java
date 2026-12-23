package com.apexbank.architecture;

import java.util.List;
import java.util.Optional;

import com.apexbank.ApexBankBackendApplication;
import com.apexbank.shared.config.ApexBankProperties;
import com.apexbank.shared.config.TimeConfig;
import com.apexbank.shared.exception.GlobalExceptionHandler;
import com.apexbank.shared.logging.TraceIdFilter;
import com.apexbank.shared.security.SecurityConfig;
import com.tngtech.archunit.core.domain.Dependency;
import com.tngtech.archunit.core.domain.JavaClass;
import com.tngtech.archunit.core.domain.JavaClasses;
import com.tngtech.archunit.core.domain.JavaModifier;
import com.tngtech.archunit.core.importer.ClassFileImporter;
import com.tngtech.archunit.core.importer.ImportOption;
import com.tngtech.archunit.lang.ArchCondition;
import com.tngtech.archunit.lang.ArchRule;
import com.tngtech.archunit.lang.ConditionEvents;
import com.tngtech.archunit.lang.SimpleConditionEvent;
import jakarta.persistence.Entity;
import org.junit.jupiter.api.Test;
import org.springframework.data.repository.Repository;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Controller;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.bind.annotation.RestControllerAdvice;
import com.apexbank.modules.auth.domain.RedisDependentDomainFixture;
import com.apexbank.shared.redis.RedisStringStore;
import org.springframework.data.redis.core.StringRedisTemplate;
import com.apexbank.shared.email.EmailSender;
import com.apexbank.modules.auth.domain.EmailDependentDomainFixture;
import com.apexbank.modules.auth.application.SmtpDependentApplicationFixture;
import org.springframework.mail.javamail.JavaMailSender;
import jakarta.mail.Session;

import static com.tngtech.archunit.lang.syntax.ArchRuleDefinition.classes;
import static com.tngtech.archunit.lang.syntax.ArchRuleDefinition.noClasses;
import static com.tngtech.archunit.library.dependencies.SlicesRuleDefinition.slices;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class ArchitectureTest {

	private static final String MODULES_PACKAGE_PREFIX = "com.apexbank.modules.";

	private static final JavaClasses PRODUCTION_CLASSES = new ClassFileImporter()
			.withImportOption(ImportOption.Predefined.DO_NOT_INCLUDE_TESTS)
			.importPackages("com.apexbank");

	static final ArchRule PRODUCTION_CLASSES_MUST_RESIDE_IN_APPROVED_PACKAGES =
			classes()
					.that().resideInAPackage("com.apexbank..")
					.and().doNotHaveSimpleName("ApexBankBackendApplication")
					.should().resideInAnyPackage(
							"com.apexbank.shared..",
							"com.apexbank.modules.."
					)
					.because("all production classes except ApexBankBackendApplication must reside in com.apexbank.shared.. or com.apexbank.modules..");

	static final ArchRule SHARED_MUST_NOT_DEPEND_ON_MODULES =
			noClasses()
					.that().resideInAPackage("com.apexbank.shared..")
					.should().dependOnClassesThat()
					.resideInAPackage("com.apexbank.modules..")
					.because("shared cross-cutting code must not depend on individual feature modules");

	static final ArchRule MODULE_CLASSES_MUST_RESIDE_IN_APPROVED_LAYERS =
			classes()
					.that().resideInAPackage("com.apexbank.modules..")
					.should().resideInAnyPackage(
							"com.apexbank.modules.*.api..",
							"com.apexbank.modules.*.application..",
							"com.apexbank.modules.*.domain..",
							"com.apexbank.modules.*.infrastructure.."
					)
					.allowEmptyShould(true)
					.because("feature modules must organize code into api, application, domain, or infrastructure layers");

	static final ArchRule DOMAIN_MUST_NOT_DEPEND_ON_OUTER_LAYERS_OR_SPRING_WEB =
			noClasses()
					.that().resideInAPackage("com.apexbank.modules.*.domain..")
					.should().dependOnClassesThat()
					.resideInAnyPackage(
							"com.apexbank.modules.*.api..",
							"com.apexbank.modules.*.application..",
							"com.apexbank.modules.*.infrastructure..",
							"com.apexbank.shared.redis..",
							"org.springframework.data.redis..",
							"io.lettuce..",
							"org.springframework.web..",
							"org.springframework.security.web..",
							"jakarta.servlet..",
							"com.apexbank.shared.email..",
							"org.springframework.mail..",
							"org.springframework.boot.mail..",
							"jakarta.mail..",
							"org.eclipse.angus.mail.."
					)
					.allowEmptyShould(true)
					.because("domain code must remain independent of API, application, infrastructure, Redis, email, and Spring Web layers");

	static final ArchRule API_AND_WEB_ENTRY_POINTS_MUST_NOT_ACCESS_PERSISTENCE_OR_INFRASTRUCTURE =
			noClasses()
					.that().resideInAPackage("com.apexbank.modules.*.api..")
					.or().areAnnotatedWith(RestController.class)
					.or().areAnnotatedWith(Controller.class)
					.or().areAnnotatedWith(RestControllerAdvice.class)
					.should().dependOnClassesThat()
					.resideInAnyPackage(
							"com.apexbank.modules.*.infrastructure..",
							"com.apexbank.shared.redis..",
							"jakarta.persistence..",
							"org.springframework.data.jpa..",
							"org.springframework.data.repository..",
							"org.springframework.data.redis..",
							"org.springframework.jdbc..",
							"io.lettuce..",
							"com.apexbank.shared.email..",
							"org.springframework.mail..",
							"org.springframework.boot.mail..",
							"jakarta.mail..",
							"org.eclipse.angus.mail.."
					)
					.orShould().dependOnClassesThat()
					.areAnnotatedWith(org.springframework.stereotype.Repository.class)
					.orShould().dependOnClassesThat()
					.areAssignableTo(Repository.class)
					.because("controllers and API DTOs must delegate to application use cases rather than directly accessing persistence or external infrastructure");

	static final ArchRule CONTROLLERS_AND_API_MUST_NOT_EXPOSE_JPA_ENTITIES =
			noClasses()
					.that().resideInAPackage("com.apexbank.modules.*.api..")
					.or().areAnnotatedWith(RestController.class)
					.or().areAnnotatedWith(Controller.class)
					.or().areAnnotatedWith(RestControllerAdvice.class)
					.should().dependOnClassesThat()
					.areAnnotatedWith(Entity.class)
					.orShould().beAnnotatedWith(Entity.class)
					.because("controllers and public API contracts must use dedicated DTOs rather than JPA @Entity classes");

	static final ArchRule APPLICATION_AND_INFRASTRUCTURE_MUST_NOT_DEPEND_ON_API_LAYER =
			noClasses()
					.that().resideInAnyPackage(
							"com.apexbank.modules.*.application..",
							"com.apexbank.modules.*.infrastructure.."
					)
					.should().dependOnClassesThat()
					.resideInAnyPackage(
							"com.apexbank.modules.*.api..",
							"org.springframework.web.bind.annotation.."
					)
					.allowEmptyShould(true)
					.because("application use cases and infrastructure implementations must not depend upward on the HTTP API layer");

	static final ArchRule MODULES_MUST_NOT_ACCESS_OTHER_MODULES_INTERNAL_OR_INFRASTRUCTURE_PACKAGES =
			classes()
					.that().resideInAPackage("com.apexbank.modules..")
					.should(notDependOnOtherModulesInternalOrInfrastructurePackages())
					.allowEmptyShould(true)
					.because("cross-module code must not directly import another module's api, infrastructure, or non-public internal implementation classes");

	static final ArchRule MODULES_MUST_BE_FREE_OF_CYCLES =
			slices()
					.matching("com.apexbank.modules.(*)..")
					.should().beFreeOfCycles()
					.allowEmptyShould(true)
					.because("feature modules must not form cyclic dependencies");

	static final ArchRule MODULES_MUST_NOT_ACCESS_MAIL_PROVIDER_LIBRARIES =
			noClasses()
					.that().resideInAPackage("com.apexbank.modules..")
					.should().dependOnClassesThat()
					.resideInAnyPackage(
							"org.springframework.mail..",
							"org.springframework.boot.mail..",
							"jakarta.mail..",
							"org.eclipse.angus.mail.."
					)
					.allowEmptyShould(true)
					.because(
							"feature modules must use the shared email contract "
									+ "rather than SMTP provider libraries"
					);
	@Test
	void productionImportContainsFoundationClassesAndExcludesTests() {
		assertThat(PRODUCTION_CLASSES.contain(ApexBankBackendApplication.class)).isTrue();
		assertThat(PRODUCTION_CLASSES.contain(ApexBankProperties.class)).isTrue();
		assertThat(PRODUCTION_CLASSES.contain(TimeConfig.class)).isTrue();
		assertThat(PRODUCTION_CLASSES.contain(GlobalExceptionHandler.class)).isTrue();
		assertThat(PRODUCTION_CLASSES.contain(TraceIdFilter.class)).isTrue();
		assertThat(PRODUCTION_CLASSES.contain(SecurityConfig.class)).isTrue();
		assertThat(PRODUCTION_CLASSES.contain(RedisStringStore.class)).isTrue();
		assertThat(PRODUCTION_CLASSES.contain(EmailSender.class)).isTrue();

		assertThat(PRODUCTION_CLASSES)
				.extracting(JavaClass::getName)
				.noneMatch(name -> name.contains("Test"))
				.doesNotContain(
						"com.apexbank.shared.exception.TraceAndExceptionHandlingTest$TestDiagnosticControllerConfig$TestDiagnosticController",
						"com.apexbank.shared.security.SecurityFoundationTest$TestSecurityEndpointsConfig$TestSecurityProbeController"
				);
	}

	@Test
	void productionClassesResideInApprovedTopLevelPackages() {
		PRODUCTION_CLASSES_MUST_RESIDE_IN_APPROVED_PACKAGES.check(PRODUCTION_CLASSES);
	}

    @Test
    void ledgerBalanceMutationIsOwnedByTheCentralPostingBoundary() {
        assertExclusiveCaller("com.apexbank.modules.finance.domain.ledger.LedgerAccount", "applyPosting",
                "com.apexbank.modules.finance.application.central.CentralLedgerPosting");
    }

    @Test
    void financialPostingIsRestrictedToTheApprovedUseCases() {
        assertExclusiveCaller("com.apexbank.modules.finance.application.central.InjectCentralFunds", "inject",
                "com.apexbank.modules.finance.api.central.CentralLedgerController");
        assertExclusiveCaller("com.apexbank.modules.finance.application.central.CentralLedgerPosting", "post",
                "com.apexbank.modules.finance.application.central.InjectCentralFunds");
        assertExclusiveCaller("com.apexbank.modules.finance.application.central.CentralLedgerPosting", "allocate",
                "com.apexbank.modules.finance.application.central.AllocateInitialBranchFunds");
        assertExclusiveCaller("com.apexbank.modules.finance.application.central.AllocateInitialBranchFunds", "allocate",
                "com.apexbank.modules.organization.application.branch.CreateBranch");
        assertExclusiveCaller("com.apexbank.modules.organization.application.branch.CreateBranch", "create",
                "com.apexbank.modules.organization.api.branch.AdminBranchController");
        assertExclusiveCaller("com.apexbank.modules.finance.infrastructure.persistence.LedgerAccountRepository",
                "lockAccounts", "com.apexbank.modules.finance.application.central.CentralLedgerPosting");
        assertExclusiveCaller("com.apexbank.modules.finance.application.central.CentralLedgerPosting", "transfer",
                "com.apexbank.modules.finance.application.central.TransferFunds");
        assertExclusiveCaller("com.apexbank.modules.finance.application.central.CentralLedgerPosting", "transferReviewed",
                "com.apexbank.modules.finance.application.central.TransferFunds");
        assertExclusiveCaller("com.apexbank.modules.finance.application.central.TransferFunds", "execute",
                "com.apexbank.modules.account.application.transfer.ExecuteAccountTransfer");
        assertExclusiveCaller("com.apexbank.modules.account.domain.Account", "applyTransferDelta",
                "com.apexbank.modules.account.application.transfer.ExecuteAccountTransfer");
        assertExclusiveCaller("com.apexbank.modules.account.domain.Account", "debitCreditCardPayment",
                "com.apexbank.modules.account.application.query.AccountAccess");
        assertExclusiveCaller("com.apexbank.modules.account.application.query.AccountAccess", "debitCreditCardPayment",
                "com.apexbank.modules.card.application.CreditCardPayments");
        assertExclusiveCaller("com.apexbank.modules.account.domain.Account", "creditCardBalanceSettlement",
                "com.apexbank.modules.account.application.query.AccountAccess");
        assertExclusiveCaller("com.apexbank.modules.account.application.query.AccountAccess", "creditCardBalanceSettlement",
                "com.apexbank.modules.card.application.CreditCardCreditSettlement");
        assertExclusiveCaller("com.apexbank.modules.finance.application.central.CreditCardSettlementPosting", "settleBalance",
                "com.apexbank.modules.card.application.CreditCardCreditSettlement");
        assertExclusiveCaller("com.apexbank.modules.finance.application.central.CentralLedgerPosting", "lockPositions",
                "com.apexbank.modules.finance.application.central.CreditCardSettlementPosting",
                "com.apexbank.modules.finance.application.central.LoanRepaymentPosting",
                "com.apexbank.modules.finance.application.central.DepositRelocationPosting");
        assertExclusiveCaller("com.apexbank.modules.finance.application.central.DepositRelocationPosting", "post",
                "com.apexbank.modules.account.application.branchtransfer.RelocateAccount");
        assertExclusiveCaller("com.apexbank.modules.finance.application.central.DepositRelocationPosting", "consolidate",
                "com.apexbank.modules.account.application.branchtransfer.RelocateAccount");
        assertExclusiveCaller("com.apexbank.modules.finance.application.central.CentralLedgerPosting", "settleBranch",
                "com.apexbank.modules.finance.application.central.DepositRelocationPosting");
        assertExclusiveCaller("com.apexbank.modules.account.domain.Account", "relocateTo",
                "com.apexbank.modules.account.application.branchtransfer.RelocateAccount");
        assertExclusiveCaller("com.apexbank.modules.finance.application.central.LoanRepaymentPosting", "post",
                "com.apexbank.modules.loan.application.LoanServicing");
        assertExclusiveCaller("com.apexbank.modules.account.domain.Account", "debitLoanPayment",
                "com.apexbank.modules.account.application.query.AccountAccess");
        assertExclusiveCaller("com.apexbank.modules.account.application.query.AccountAccess", "debitLoanPayment",
                "com.apexbank.modules.loan.application.LoanServicing");
        assertExclusiveCaller("com.apexbank.modules.finance.application.central.CentralLedgerPosting", "increaseCreditCardSettlementDeposits",
                "com.apexbank.modules.finance.application.central.CreditCardSettlementPosting");
        assertExclusiveCaller("com.apexbank.modules.account.domain.Account", "debitCardPurchase",
                "com.apexbank.modules.account.application.query.AccountAccess");
        assertExclusiveCaller("com.apexbank.modules.finance.application.central.CentralLedgerPosting", "postDebitCardPurchase",
                "com.apexbank.modules.finance.application.central.DebitCardPurchasePosting");
        assertExclusiveCaller("com.apexbank.modules.account.infrastructure.persistence.AccountRepository", "lockForTransfer",
                "com.apexbank.modules.account.application.transfer.ExecuteAccountTransfer");
        assertExclusiveCaller("com.apexbank.modules.auth.application.otp.CustomerAccountOtp", "authorizeTransfer",
                "com.apexbank.modules.account.application.transfer.ExecuteAccountTransfer");
        assertExclusiveCaller("com.apexbank.modules.upi.application.UpiRecipients", "lockCurrent",
                "com.apexbank.modules.account.application.transfer.ExecuteAccountTransfer");
        assertExclusiveCaller("com.apexbank.modules.auth.application.otp.UpiPinOperations", "authenticateForPayment",
                "com.apexbank.modules.account.application.transfer.ExecuteAccountTransfer");
        assertExclusiveCaller("com.apexbank.modules.auth.application.otp.UpiPinOperations", "requireCurrentPaymentProof",
                "com.apexbank.modules.account.application.transfer.ExecuteAccountTransfer");
        assertExclusiveCaller("com.apexbank.modules.finance.application.history.TransactionHistory", "list",
                "com.apexbank.modules.account.application.transfer.ReadTransactions");
    }

    @Test
    void accountOpeningBalanceMutationsAreRestrictedToFinancePosting() {
        String central = "com.apexbank.modules.finance.application.central.";
        String account = "com.apexbank.modules.account.";
        assertExclusiveCaller(central + "CentralLedgerPosting", "fundOpening", central + "FundAccountOpening");
        assertExclusiveCaller(central + "FundAccountOpening$NewAccount", "openWithCredit",
                central + "CentralLedgerPosting");
        assertExclusiveCaller(account + "domain.Account", "applyOpeningCredit",
                account + "application.opening.PrepareAccountOpening");
        assertExclusiveCaller("com.apexbank.modules.finance.domain.ledger.BranchFinancialPosition",
                "creditCustomerDeposits", central + "CentralLedgerPosting");
    }

    @Test
    void accountOpeningCoordinatesFinanceAndTheDefaultUpiOnlyThroughApplicationBoundaries() {
        String useCase = "com.apexbank.modules.account.application.opening.OpenCustomerAccount";
        String defaultUpi = "com.apexbank.modules.upi.application.DefaultPhoneUpi";
        assertExclusiveCaller(useCase, "open",
                "com.apexbank.modules.account.api.opening.AccountOpeningController");
        assertExclusiveCaller("com.apexbank.modules.finance.application.central.FundAccountOpening", "fund", useCase);
        assertExclusiveCaller(defaultUpi, "lock", useCase);
        assertExclusiveCaller(defaultUpi, "activate", useCase);
        assertExclusiveCaller("com.apexbank.modules.organization.application.branch.AccountOpeningBranches",
                "lockSelectableBranch", useCase);
        assertExclusiveCaller("com.apexbank.modules.account.infrastructure.persistence.AccountOpeningResults",
                "storePrimarySnapshot", useCase);
        assertExclusiveCaller("com.apexbank.modules.upi.domain.identity.Upi", "activateDefaultForOpening", defaultUpi);
    }

    @Test
    void financeDoesNotDependOnCustomerOrPaymentModules() {
        noClasses().that().resideInAPackage("com.apexbank.modules.finance..")
                .should().dependOnClassesThat().resideInAnyPackage("com.apexbank.modules.customer..",
                        "com.apexbank.modules.account..", "com.apexbank.modules.upi..")
                .check(PRODUCTION_CLASSES);
    }

    @Test
    void financePersistenceModelsStayWithinFinance() {
        noClasses().that().resideOutsideOfPackage("com.apexbank.modules.finance..")
                .should().dependOnClassesThat().resideInAnyPackage("com.apexbank.modules.finance.domain.transaction..",
                        "com.apexbank.modules.finance.domain.ledger..")
                .check(PRODUCTION_CLASSES);
    }

    @Test
    void organizationPersistenceModelsStayWithinOrganization() {
        noClasses().that().resideOutsideOfPackage("com.apexbank.modules.organization..")
                .should().dependOnClassesThat().resideInAnyPackage("com.apexbank.modules.organization.domain..",
                        "com.apexbank.modules.organization.infrastructure..")
                .check(PRODUCTION_CLASSES);
    }

    @Test
    void managerManagementUsesOnlyTheApprovedApplicationEntrypoints() {
        String management = "com.apexbank.modules.organization.application.management.";
        String controller = "com.apexbank.modules.organization.api.management.AdminManagerManagementController";
        assertExclusiveCaller(management + "ReplaceBranchManager", "replace", controller);
        assertExclusiveCaller(management + "ManagerDeactivation", "schedule", controller);
        assertExclusiveCaller(AUTH + "application.identity.ManagerIdentityService",
                "deactivateDueManager", management + "ProcessManagerDeactivation");
        assertExclusiveCaller(management + "ProcessManagerDeactivation", "process",
                management + "ManagerDeactivationReconciliation");
        assertExclusiveCaller(management + "ManagerDeactivationReconciliation", "runDueBatch",
                management + "LocalManagerDeactivationScheduling");
        assertExclusiveCaller(AUTH + "infrastructure.persistence.identity.ManagerReactivationStore",
                "record", AUTH + "application.identity.ManagerIdentityService");
        assertExclusiveCaller(AUTH + "application.provisioning.EmployeeProvisioning",
                "reactivateManager", AUTH + "api.provisioning.ManagerReactivationController");
    }

    @Test
    void organizationProfileUpdatesAndBranchSelectionUseTheApprovedControllers() {
        String organization = "com.apexbank.modules.organization.";
        assertExclusiveCaller(organization + "application.branch.UpdateBranchDetails", "update",
                organization + "api.query.AdminOrganizationQueryController");
        assertExclusiveCaller(organization + "application.management.ManagerBranchAccess", "assignedBranches",
                organization + "api.query.ManagerAssignedBranchesController");
    }

	@Test
	void sharedCodeDoesNotDependOnFeatureModules() {
		SHARED_MUST_NOT_DEPEND_ON_MODULES.check(PRODUCTION_CLASSES);
	}

	@Test
	void moduleClassesResideInApprovedLayers() {
		MODULE_CLASSES_MUST_RESIDE_IN_APPROVED_LAYERS.check(PRODUCTION_CLASSES);
	}

	@Test
	void domainLayerRemainsPureAndIndependentOfSpringWeb() {
		DOMAIN_MUST_NOT_DEPEND_ON_OUTER_LAYERS_OR_SPRING_WEB.check(PRODUCTION_CLASSES);
	}

	@Test
	void apiAndWebEntryPointsDoNotAccessPersistenceOrInfrastructureDirectly() {
		API_AND_WEB_ENTRY_POINTS_MUST_NOT_ACCESS_PERSISTENCE_OR_INFRASTRUCTURE.check(PRODUCTION_CLASSES);
	}

	@Test
	void controllersAndApiDoNotExposeJpaEntities() {
		CONTROLLERS_AND_API_MUST_NOT_EXPOSE_JPA_ENTITIES.check(PRODUCTION_CLASSES);
	}

	@Test
	void applicationAndInfrastructureDoNotDependOnApiLayer() {
		APPLICATION_AND_INFRASTRUCTURE_MUST_NOT_DEPEND_ON_API_LAYER.check(PRODUCTION_CLASSES);
	}

	@Test
	void modulesDoNotAccessOtherModulesInternalOrInfrastructurePackages() {
		MODULES_MUST_NOT_ACCESS_OTHER_MODULES_INTERNAL_OR_INFRASTRUCTURE_PACKAGES.check(PRODUCTION_CLASSES);
		MODULES_MUST_BE_FREE_OF_CYCLES.check(PRODUCTION_CLASSES);
	}

	@Test
	void controlledViolatingFixturesAreRejectedByArchitectureRules() {
		JavaClasses unapprovedPackageFixture = new ClassFileImporter()
				.importClasses(UnapprovedTopLevelPackageFixture.class);

		assertThatThrownBy(() -> PRODUCTION_CLASSES_MUST_RESIDE_IN_APPROVED_PACKAGES.check(unapprovedPackageFixture))
				.isInstanceOf(AssertionError.class)
				.hasMessageContaining(UnapprovedTopLevelPackageFixture.class.getName());

		JavaClasses controllerWithRepositoryFixture = new ClassFileImporter()
				.importClasses(ControllerDependingOnRepositoryFixture.class, SampleRepositoryFixture.class);

		assertThatThrownBy(() -> API_AND_WEB_ENTRY_POINTS_MUST_NOT_ACCESS_PERSISTENCE_OR_INFRASTRUCTURE
				.check(controllerWithRepositoryFixture))
				.isInstanceOf(AssertionError.class)
				.hasMessageContaining(ControllerDependingOnRepositoryFixture.class.getName());

		JavaClasses controllerWithJdbcFixture = new ClassFileImporter()
				.importClasses(ControllerDependingOnJdbcFixture.class, JdbcClient.class);

		assertThatThrownBy(() -> API_AND_WEB_ENTRY_POINTS_MUST_NOT_ACCESS_PERSISTENCE_OR_INFRASTRUCTURE
				.check(controllerWithJdbcFixture))
				.isInstanceOf(AssertionError.class)
				.hasMessageContaining(ControllerDependingOnJdbcFixture.class.getName());
	}

	@Test
	void controllerDependingOnRedisInfrastructureIsRejected() {
		JavaClasses fixture = new ClassFileImporter()
				.importClasses(
						ControllerDependingOnRedisFixture.class
				);

		assertThatThrownBy(() ->
				API_AND_WEB_ENTRY_POINTS_MUST_NOT_ACCESS_PERSISTENCE_OR_INFRASTRUCTURE
						.check(fixture))
				.isInstanceOf(AssertionError.class)
				.hasMessageContaining(
						RedisStringStore.class.getName())
				.hasMessageContaining(
						StringRedisTemplate.class.getName());
	}

	@Test
	void domainDependingOnRedisInfrastructureIsRejected() {
		JavaClasses fixture = new ClassFileImporter()
				.importClasses(RedisDependentDomainFixture.class);

		assertThatThrownBy(() ->
				DOMAIN_MUST_NOT_DEPEND_ON_OUTER_LAYERS_OR_SPRING_WEB
						.check(fixture))
				.isInstanceOf(AssertionError.class)
				.hasMessageContaining(
						RedisStringStore.class.getName())
				.hasMessageContaining(
						StringRedisTemplate.class.getName());
	}

	@Test
	void domainDependingOnEmailInfrastructureIsRejected() {
		JavaClasses fixture = new ClassFileImporter()
				.importClasses(EmailDependentDomainFixture.class);

		assertThatThrownBy(() ->
				DOMAIN_MUST_NOT_DEPEND_ON_OUTER_LAYERS_OR_SPRING_WEB
						.check(fixture))
				.isInstanceOf(AssertionError.class)
				.hasMessageContaining(EmailSender.class.getName())
				.hasMessageContaining(JavaMailSender.class.getName());
	}

	@Test
	void controllerDependingOnEmailInfrastructureIsRejected() {
		JavaClasses fixture = new ClassFileImporter()
				.importClasses(ControllerDependingOnEmailFixture.class);

		assertThatThrownBy(() ->
				API_AND_WEB_ENTRY_POINTS_MUST_NOT_ACCESS_PERSISTENCE_OR_INFRASTRUCTURE
						.check(fixture))
				.isInstanceOf(AssertionError.class)
				.hasMessageContaining(EmailSender.class.getName())
				.hasMessageContaining(JavaMailSender.class.getName());
	}

	@Test
	void modulesDoNotAccessMailProviderLibrariesDirectly() {
		MODULES_MUST_NOT_ACCESS_MAIL_PROVIDER_LIBRARIES
				.check(PRODUCTION_CLASSES);
	}

	@Test
	void applicationDependingOnMailProviderLibrariesIsRejected() {
		JavaClasses fixture = new ClassFileImporter()
				.importClasses(SmtpDependentApplicationFixture.class);

		assertThatThrownBy(() ->
				MODULES_MUST_NOT_ACCESS_MAIL_PROVIDER_LIBRARIES
						.check(fixture))
				.isInstanceOf(AssertionError.class)
				.hasMessageContaining(JavaMailSender.class.getName())
				.hasMessageContaining(Session.class.getName())
				.hasMessageNotContaining(EmailSender.class.getName());
	}

    @Test
    void financialAccountLocksUseTheAuthorizedAccountBoundary() {
        assertExclusiveCaller("com.apexbank.modules.account.infrastructure.persistence.AccountRepository",
                "findOwnedForUpdate", "com.apexbank.modules.account.application.query.AccountAccess");
        assertExclusiveCaller("com.apexbank.modules.account.infrastructure.persistence.AccountRepository",
                "findAtBranchForUpdate", "com.apexbank.modules.account.application.query.AccountAccess");
        assertExclusiveCaller("com.apexbank.modules.account.infrastructure.persistence.AccountRepository",
                "findByIdForUpdate", "com.apexbank.modules.account.application.lifecycle.AccountExpiry",
                "com.apexbank.modules.account.application.beneficiary.Beneficiaries");
        assertExclusiveCaller("com.apexbank.modules.auth.application.otp.CustomerAccountOtp", "consumeBeneficiary",
                "com.apexbank.modules.account.application.beneficiary.Beneficiaries");
        assertExclusiveCaller("com.apexbank.modules.account.domain.Account", "beginClosureCooling",
                "com.apexbank.modules.account.application.closure.AccountClosures");
        assertExclusiveCaller("com.apexbank.modules.upi.application.DefaultPhoneUpi", "clearClosedAccount",
                "com.apexbank.modules.account.application.lifecycle.AccountExpiry");
        assertExclusiveCaller("com.apexbank.modules.upi.domain.identity.Upi", "reserveAfterClosure",
                "com.apexbank.modules.upi.application.DefaultPhoneUpi");
        assertExclusiveCaller("com.apexbank.modules.upi.application.DefaultPhoneUpi", "remap",
                "com.apexbank.modules.account.application.mapping.ChangeDefaultPhoneUpi");
        assertExclusiveCaller("com.apexbank.modules.account.application.query.AccountAccess", "lockForFinancialActivity",
                "com.apexbank.modules.account.application.mapping.ChangeDefaultPhoneUpi");
        assertExclusiveCaller("com.apexbank.modules.account.application.query.AccountAccess", "lockEligibleAccount",
                "com.apexbank.modules.account.application.query.AccountAccess",
                "com.apexbank.modules.account.application.mapping.ManageCustomUpis");
        assertExclusiveCaller("com.apexbank.modules.upi.infrastructure.persistence.identity.UpiRepository",
                "deleteCustomForClosedAccount", "com.apexbank.modules.upi.application.DefaultPhoneUpi");
        assertExclusiveCaller("com.apexbank.modules.upi.domain.identity.Upi", "remapDefault",
                "com.apexbank.modules.upi.application.DefaultPhoneUpi");
    }

    @Test
    void accountPersistenceModelIsOwnedByTheAccountModule() {
        noClasses().that().resideOutsideOfPackage("com.apexbank.modules.account..")
                .should().dependOnClassesThat().haveFullyQualifiedName("com.apexbank.modules.account.domain.Account")
                .because("other modules should use Account application boundaries")
                .check(PRODUCTION_CLASSES);
    }

	@Test
	void upiUsesOnlyCustomerApplicationBoundary() {

		noClasses()
				.that()
				.resideInAPackage(
						"com.apexbank.modules.upi.."
				)
				.should()
				.dependOnClassesThat()
				.resideInAnyPackage(
						"com.apexbank.modules.customer.domain..",
						"com.apexbank.modules.customer.infrastructure..",
						"com.apexbank.modules.customer.api.."
				)
				.because(
						"UPI must access customer identity through "
								+ "the customer application boundary"
				)
				.check(PRODUCTION_CLASSES);
	}

	private static ArchCondition<JavaClass> notDependOnOtherModulesInternalOrInfrastructurePackages() {
		return new ArchCondition<>("not depend on another module's api, infrastructure, or non-public internal classes") {
			@Override
			public void check(JavaClass origin, ConditionEvents events) {
				Optional<String> originModuleOpt = extractModuleName(origin.getPackageName());
				if (originModuleOpt.isEmpty()) {
					return;
				}
				String originModule = originModuleOpt.get();

				for (Dependency dependency : origin.getDirectDependenciesFromSelf()) {
					JavaClass target = dependency.getTargetClass();
					Optional<String> targetModuleOpt = extractModuleName(target.getPackageName());
					if (targetModuleOpt.isEmpty()) {
						continue;
					}
					String targetModule = targetModuleOpt.get();
					if (originModule.equals(targetModule)) {
						continue;
					}

					String targetPackage = target.getPackageName();
					String moduleRoot = MODULES_PACKAGE_PREFIX + targetModule;
					boolean inForbiddenLayer = targetPackage.startsWith(moduleRoot + ".infrastructure")
							|| targetPackage.startsWith(moduleRoot + ".api")
							|| targetPackage.contains(".internal");
					boolean nonPublicTarget = !target.getModifiers().contains(JavaModifier.PUBLIC);

					if (inForbiddenLayer || nonPublicTarget) {
						String message = String.format(
								"Module '%s' class %s must not depend on module '%s' restricted class %s (%s)",
								originModule,
								origin.getName(),
								targetModule,
								target.getName(),
								dependency.getDescription()
						);
						events.add(SimpleConditionEvent.violated(origin, message));
					}
				}
			}
		};
	}

	private static Optional<String> extractModuleName(String packageName) {
		if (!packageName.startsWith(MODULES_PACKAGE_PREFIX)) {
			return Optional.empty();
		}
		String remainder = packageName.substring(MODULES_PACKAGE_PREFIX.length());
		if (remainder.isBlank()) {
			return Optional.empty();
		}
		int dotIndex = remainder.indexOf('.');
		String moduleName = dotIndex >= 0 ? remainder.substring(0, dotIndex) : remainder;
		return moduleName.isBlank() ? Optional.empty() : Optional.of(moduleName);
	}

	static class UnapprovedTopLevelPackageFixture {
	}

	@org.springframework.stereotype.Repository
	static class SampleRepositoryFixture {
	}

	@RestController
	static class ControllerDependingOnRepositoryFixture {

		private SampleRepositoryFixture repository;

		SampleRepositoryFixture repository() {
			return repository;
		}

	}

	@RestController
	static class ControllerDependingOnJdbcFixture {

		private JdbcClient jdbcClient;

		JdbcClient jdbcClient() {
			return jdbcClient;
		}

	}

	@RestController
	static class ControllerDependingOnRedisFixture {

		private RedisStringStore redisStringStore;

		private StringRedisTemplate redisTemplate;
	}

	@RestController
	static class ControllerDependingOnEmailFixture {

		private EmailSender emailSender;

		private JavaMailSender javaMailSender;
	}

	private static final String AUTH = "com.apexbank.modules.auth.";
	private static final String JWT_INFRASTRUCTURE =
			AUTH + "infrastructure.security.jwt";

	private static final String TOKEN_APPLICATION =
			AUTH + "application.token";

	private static final String SHARED_SECURITY =
			"com.apexbank.shared.security";
	private static final String OTP_APPLICATION = AUTH + "application.otp";
	private static final String REGISTRATION_APPLICATION = AUTH + "application.registration";
	private static final String REGISTRATION_CONTEXT = REGISTRATION_APPLICATION + ".context";
	private static final String REGISTRATION_OTP_BOUNDARY = OTP_APPLICATION + ".RegistrationOtpOperations";

	@Test
	void registrationClassesHaveCorrectOwnershipAndVisibility() {
		assertOwnedType(REGISTRATION_APPLICATION, "RegistrationInitiationService", true);
		assertOwnedType(REGISTRATION_APPLICATION, "RegistrationCompletionService", true);
		assertOwnedType(REGISTRATION_APPLICATION, "RegistrationInput", true);
		assertOwnedType(REGISTRATION_APPLICATION, "RegistrationIdentityValidator", false);
		assertOwnedType(REGISTRATION_APPLICATION, "RegistrationPersistenceFailureMapper", false);
		assertOwnedType(REGISTRATION_CONTEXT, "RegistrationContext", true);
		assertOwnedType(REGISTRATION_CONTEXT, "NormalizedIdentity", true);
		assertOwnedType(AUTH + "infrastructure.config.registration", "RegistrationCompletionConfig", null);
		assertOwnedType(AUTH + "infrastructure.config.registration", "RegistrationCompletionProperties", null);
		assertOwnedType(AUTH + "api.security", "OtpClientIpResolver", true);
	}

	@Test
	void otpApplicationExposesOnlyApprovedPublicBoundaries() {
		for (String name : java.util.List.of("OtpAbuseProtection", "OtpActiveCache",
				"OtpChallengeConsumer", "OtpChallengeIssuer", "OtpChallengeRotator",
				"OtpChallengeVerifier", "OtpIssuanceDelivery", "OtpPolicyResolver",
				"OtpRecoveryIdentity", "OtpRequestContext", "OtpVerificationOutcome", "OtpVerificationContract",
				"RegistrationOtpIssuer", "LoginChallengeState", "LoginOtpPolicyResolver", "EmployeeLoginOtpProperties",
				"RecoveryChallengeState", "PasswordChangeChallengeState",
				"CustomerEmailChangeOperations", "CustomerEmailChangeCompletion",
				"EmailChangeAccountAccess", "EmailChangeChallengeState", "ProvisioningChallengeBinding")) {
			assertOwnedType(OTP_APPLICATION, name, false);
		}
		assertOwnedType(OTP_APPLICATION, "OtpChallengeApplicationService", true);
		assertOwnedType(OTP_APPLICATION, "RegistrationOtpOperations", true);
		assertOwnedType(OTP_APPLICATION, "LoginOtpOperations", true);
		assertOwnedType(OTP_APPLICATION, "RecoveryOtpIssuer", true);
		assertOwnedType(OTP_APPLICATION, "EmployeeRecovery", true);
		assertOwnedType(OTP_APPLICATION, "PasswordChangeOperations", true);
		assertOwnedType(OTP_APPLICATION, "ProvisioningStepUpOperations", true);
		assertOwnedType(OTP_APPLICATION, "CustomerAccountOtp", true);
		assertOwnedType(OTP_APPLICATION, "CustomerTelegramLink", true);
		assertOwnedType(OTP_APPLICATION, "TelegramOtp", false);
		assertOwnedType(OTP_APPLICATION, "TelegramPolling", false);
		assertOwnedType(OTP_APPLICATION, "UpiPinOperations", true);
		var allowed = java.util.Set.of(
				OTP_APPLICATION + ".OtpChallengeApplicationService",
				OTP_APPLICATION + ".OtpChallengeApplicationService$VerificationResponse",
				OTP_APPLICATION + ".OtpChallengeApplicationService$ResendResponse",
				OTP_APPLICATION + ".CustomerTelegramLink",
				OTP_APPLICATION + ".CustomerTelegramLink$Factor",
				OTP_APPLICATION + ".CustomerTelegramLink$PendingLink",
				REGISTRATION_OTP_BOUNDARY,
				REGISTRATION_OTP_BOUNDARY + "$IssuedRegistrationChallenge",
				REGISTRATION_OTP_BOUNDARY + "$ConsumptionRejectedException",
				OTP_APPLICATION + ".LoginOtpOperations",
				OTP_APPLICATION + ".LoginOtpOperations$Challenge",
				OTP_APPLICATION + ".LoginOtpOperations$CompletionIdentity",
				OTP_APPLICATION + ".RecoveryOtpIssuer",
				OTP_APPLICATION + ".RecoveryOtpIssuer$Challenge",
				OTP_APPLICATION + ".EmployeeRecovery",
				OTP_APPLICATION + ".EmployeeRecovery$Challenge",
				OTP_APPLICATION + ".PasswordChangeOperations",
				OTP_APPLICATION + ".PasswordChangeOperations$Challenge",
				OTP_APPLICATION + ".ProvisioningStepUpOperations",
				OTP_APPLICATION + ".CustomerAccountOtp",
				OTP_APPLICATION + ".CustomerAccountOtp$Challenge",
				OTP_APPLICATION + ".CustomerAccountOtp$Operation",
				OTP_APPLICATION + ".CustomerAccountOtp$CardAction",
				OTP_APPLICATION + ".CustomerAccountOtp$LoanAction",
				OTP_APPLICATION + ".CustomerAccountOtp$TransferIntent",
				OTP_APPLICATION + ".CustomerAccountOtp$VerifiedBeneficiary",
				OTP_APPLICATION + ".UpiPinOperations",
				OTP_APPLICATION + ".UpiPinOperations$Operation",
				OTP_APPLICATION + ".UpiPinOperations$PaymentProof",
				OTP_APPLICATION + ".ProvisioningStepUpOperations$Challenge"
		);
		for (JavaClass type : PRODUCTION_CLASSES) {
			if (inPackageTree(type, OTP_APPLICATION) && type.getModifiers().contains(JavaModifier.PUBLIC)) {
				assertThat(allowed).as("Public OTP type: %s", type.getName()).contains(type.getName());
			}
		}
	}

	@Test
	void registrationWorkflowsUseOnlyTheOtpBoundary() {
		for (JavaClass origin : PRODUCTION_CLASSES) {
			if (!origin.getPackageName().equals(REGISTRATION_APPLICATION)) continue;
			boolean usesBoundary = false;
			for (Dependency dependency : origin.getDirectDependenciesFromSelf()) {
				JavaClass target = dependency.getTargetClass();
				if (!inPackageTree(target, OTP_APPLICATION)) continue;
				assertThat(isRegistrationOtpBoundary(target)).as(dependency.getDescription()).isTrue();
				if (target.getName().equals(REGISTRATION_OTP_BOUNDARY)) usesBoundary = true;
			}
			if (origin.getName().equals(REGISTRATION_APPLICATION + ".RegistrationInitiationService")
					|| origin.getName().equals(REGISTRATION_APPLICATION + ".RegistrationCompletionService")) {
				assertThat(usesBoundary).as("Workflow must use OTP boundary: %s", origin.getName()).isTrue();
			}
		}
	}

	@Test
	void otpApplicationCannotDependOnRegistrationOrchestration() {
		for (JavaClass origin : PRODUCTION_CLASSES) {
			if (!inPackageTree(origin, OTP_APPLICATION)) continue;
			for (Dependency dependency : origin.getDirectDependenciesFromSelf()) {
				JavaClass target = dependency.getTargetClass();
				if (inPackageTree(target, REGISTRATION_APPLICATION)) {
					assertThat(inPackageTree(target, REGISTRATION_CONTEXT)).as(dependency.getDescription()).isTrue();
				}
			}
		}
	}

	@Test
	void registrationContextDoesNotDependOnAuthWorkflowOrOtpApplication() {
		noClasses().that().resideInAPackage(REGISTRATION_CONTEXT + "..")
				.should().dependOnClassesThat().resideInAnyPackage(
						REGISTRATION_APPLICATION, OTP_APPLICATION + "..")
				.check(PRODUCTION_CLASSES);
	}

	@Test
	void registrationOtpBoundaryIsNotUsedByUnrelatedComponents() {
		for (JavaClass origin : PRODUCTION_CLASSES) {
			if (inPackageTree(origin, OTP_APPLICATION)) continue;
			for (Dependency dependency : origin.getDirectDependenciesFromSelf()) {
				if (!isRegistrationOtpBoundary(dependency.getTargetClass())) continue;
				assertThat(origin.getPackageName()).as(dependency.getDescription()).isEqualTo(REGISTRATION_APPLICATION);
			}
		}
	}

	@Test
	void customerRecoveryUsesTheDedicatedOtpBoundary() {
		String recovery = AUTH + "application.recovery";
		String boundary = OTP_APPLICATION + ".RecoveryOtpIssuer";
		for (JavaClass origin : PRODUCTION_CLASSES) {
			if (inPackageTree(origin, OTP_APPLICATION)) continue;
			for (Dependency dependency : origin.getDirectDependenciesFromSelf()) {
				var target = dependency.getTargetClass();
				boolean recoveryBoundary = target.getName().equals(boundary)
						|| target.getName().startsWith(boundary + "$");
				if (recoveryBoundary || (inPackageTree(origin, recovery) && inPackageTree(target, OTP_APPLICATION))) {
					assertThat(recoveryBoundary && inPackageTree(origin, recovery))
							.as(dependency.getDescription()).isTrue();
				}
			}
		}
	}

	@Test
	void otpInternalTypesAreNotAccessedOutsideOtpApplication() {
		for (JavaClass origin : PRODUCTION_CLASSES) {
			if (inPackageTree(origin, OTP_APPLICATION)) continue;
			for (Dependency dependency : origin.getDirectDependenciesFromSelf()) {
				JavaClass target = dependency.getTargetClass();
				if (inPackageTree(target, OTP_APPLICATION)) {
					assertThat(target.getModifiers()).as(dependency.getDescription()).contains(JavaModifier.PUBLIC);
				}
			}
		}
	}

	@Test
	void jwtClassesHaveCorrectOwnershipAndVisibility() {

		for (String name : java.util.List.of(
				"JwtCryptoProperties",
				"JwtSigningKeys",
				"JwtCryptoConfig",
				"JwtTokenType",
				"JwtTokenValidator",
				"JwtTokenService",
				"JwtAuthenticatedIdentity"
		)) {

			assertOwnedType(
					JWT_INFRASTRUCTURE,
					name,
					false
			);
		}

		assertOwnedType(
				TOKEN_APPLICATION,
				"TokenOperations",
				true
		);

		assertOwnedType(
				SHARED_SECURITY,
				"AuthenticatedIdentity",
				true
		);

		assertOwnedType(
				SHARED_SECURITY,
				"StrictBearerTokenResolver",
				false
		);

		assertOwnedType(
				"com.apexbank.shared.logging",
				"SafeSecurityLogFilter",
				true
		);
	}

	@Test
	void tokenApplicationBoundaryDoesNotExposeJwtLibraries() {

		noClasses()
				.that()
				.resideInAPackage(
						TOKEN_APPLICATION + ".."
				)
				.should()
				.dependOnClassesThat()
				.resideInAnyPackage(
						JWT_INFRASTRUCTURE + "..",
						"com.nimbusds..",
						"org.springframework.security.oauth2..",
						"org.springframework.security.web..",
						"org.springframework.web..",
						"jakarta.servlet..",
						"jakarta.persistence.."
				)
				.because(
						"token operations must expose an "
								+ "application-level contract"
				)
				.check(PRODUCTION_CLASSES);
	}

	@Test
	void jwtLibrariesAreRestrictedToSecurityInfrastructure() {

		noClasses()
				.that()
				.resideOutsideOfPackages(
						JWT_INFRASTRUCTURE + "..",
						SHARED_SECURITY + ".."
				)
				.should()
				.dependOnClassesThat()
				.resideInAnyPackage(
						"com.nimbusds..",
						"org.springframework.security.oauth2.."
				)
				.because(
						"JWT library implementation details "
								+ "must remain inside security infrastructure"
				)
				.check(PRODUCTION_CLASSES);
	}

	@Test
	void jwtImplementationIsNotAccessedOutsideItsPackage() {

		noClasses()
				.that()
				.resideOutsideOfPackages(
						JWT_INFRASTRUCTURE + ".."
				)
				.should()
				.dependOnClassesThat()
				.resideInAPackage(
						JWT_INFRASTRUCTURE + ".."
				)
				.because(
						"JWT implementation classes are internal "
								+ "to the authentication infrastructure"
				)
				.check(PRODUCTION_CLASSES);
	}

	@Test
	void onlyAuthenticationModuleCanAccessTokenIssuanceBoundary() {

		noClasses()
				.that()
				.resideOutsideOfPackages(
						AUTH + "..".substring(1)
				)
				.should()
				.dependOnClassesThat()
				.resideInAPackage(
						TOKEN_APPLICATION + ".."
				)
				.because(
						"unrelated modules must not issue "
								+ "authentication tokens"
				)
				.check(PRODUCTION_CLASSES);
	}

	@Test
	void loginFoundationClassesHaveCorrectOwnershipAndVisibility() {
		String application = AUTH + "application.login";
		String infrastructure = AUTH + "infrastructure.security.login";
		for (String name : java.util.List.of("LoginCredentials", "LoginPasswordVerifier",
				"LoginCredentialVerifier", "LoginService", "VerifiedIdentity", "LoginInitiationService", "LoginCompletionService")) {
			assertOwnedType(application, name, false);
		}
		assertOwnedType(application, "LoginAbuseProtection", true);
		assertOwnedType(AUTH + "application.identity", "IdentityEligibilityService", true);
		for (String name : java.util.List.of("LoginRateLimiter", "LoginRateLimitProperties",
				"LoginRateLimitConfig", "LoginRateLimitKeyFactory")) {
			assertOwnedType(infrastructure, name, false);
		}
		assertOwnedType(application, "LoginHttpOperations", true);
		var allowedPublicTypes = java.util.Set.of(application + ".LoginHttpOperations",
				application + ".LoginHttpOperations$Challenge", application + ".LoginHttpOperations$Session",
				application + ".LoginAbuseProtection",
				application + ".LoginAbuseProtection$Reservation", application + ".LoginAbuseProtection$Outcome",
				application + ".EmployeeCurrentPasswordVerification", application + ".EmployeeCurrentPasswordVerification$Evidence");
		for (JavaClass type : PRODUCTION_CLASSES) {
			if (inPackageTree(type, application) && type.getModifiers().contains(JavaModifier.PUBLIC)) {
				assertThat(allowedPublicTypes).as("Public login application type: %s", type.getName())
						.contains(type.getName());
			}
		}
	}

	@Test
	void loginFoundationRestrictsOtpAndTokenIssuanceToApprovedWorkflows() {
		String application = AUTH + "application.login";
		String infrastructure = AUTH + "infrastructure.security.login";
		String boundary = application + ".LoginAbuseProtection";
		for (JavaClass origin : PRODUCTION_CLASSES) {
			boolean loginApplication = inPackageTree(origin, application);
			boolean loginInfrastructure = inPackageTree(origin, infrastructure);
			boolean initiation = origin.getName().equals(application + ".LoginInitiationService");
			boolean completion = origin.getName().equals(application + ".LoginCompletionService");
			for (Dependency dependency : origin.getDirectDependenciesFromSelf()) {
				JavaClass target = dependency.getTargetClass();
				if (inPackageTree(target, application) && !loginApplication) {
					boolean authHttp = inPackageTree(origin, AUTH + "api.login")
							&& (target.getName().equals(application + ".LoginHttpOperations")
							|| target.getName().startsWith(application + ".LoginHttpOperations$"));
					boolean provisioning = isEmployeePrivilegedOtpBoundary(origin)
							&& isEmployeeCurrentPasswordVerification(target, application);
					assertThat(authHttp || provisioning || (loginInfrastructure && (target.getName().equals(boundary)
							|| target.getName().startsWith(boundary + "$"))))
							.as(dependency.getDescription()).isTrue();
				}
				if (inPackageTree(target, infrastructure) && !loginInfrastructure) {
					assertThat(false).as(dependency.getDescription()).isTrue();
				}
				if (loginApplication || loginInfrastructure) {
					assertThat((inPackageTree(target, OTP_APPLICATION)
							&& !((initiation || completion) && isLoginOtpBoundary(target)))
							|| (inPackageTree(target, TOKEN_APPLICATION) && !completion)
							|| target.getPackageName().startsWith("org.springframework.security.core.context"))
							.as(dependency.getDescription()).isFalse();
				}
			}
		}
	}

    @Test
    void loginOtpUsesOnlyVerifiedCredentialEvidenceAndAcyclicBoundaries() {
        String login = AUTH + "application.login";
        String identity = AUTH + "application.identity";
        var evidence = com.apexbank.modules.auth.application.identity.VerifiedLoginState.class;
        assertOwnedType(identity, "VerifiedLoginState", true);
        assertOwnedType(identity, "AuthenticationEmailResolver", true);
        var implementors = new java.util.ArrayList<String>();
        for (JavaClass origin : PRODUCTION_CLASSES) {
            if (origin.isAssignableTo(evidence) && !origin.isInterface()) {
                implementors.add(origin.getName());
            }
            for (Dependency dependency : origin.getDirectDependenciesFromSelf()) {
                JavaClass target = dependency.getTargetClass();
                if (isLoginOtpBoundary(target) && !inPackageTree(origin, OTP_APPLICATION)) {
                    assertThat(origin.getName()).as(dependency.getDescription())
                            .isIn(login + ".LoginInitiationService", login + ".LoginCompletionService");
                }
                if (inPackageTree(origin, identity)) {
                    assertThat(inPackageTree(target, login) || inPackageTree(target, OTP_APPLICATION))
                            .as(dependency.getDescription()).isFalse();
                }
                if (inPackageTree(origin, OTP_APPLICATION)) {
                    if (inPackageTree(target, login)) {
                        assertThat(isEmployeePrivilegedOtpBoundary(origin)
                                && isEmployeeCurrentPasswordVerification(target, login))
                                .as(dependency.getDescription()).isTrue();
                    }
                }
            }
        }
        assertThat(implementors).containsExactly(login + ".LoginCredentialVerifier$VerifiedIdentity");
    }

    @Test
    void loginCompletionAndCookieHaveNarrowOwnership() {
        String login = AUTH + "application.login";
        String completion = login + ".LoginCompletionService";
        String boundary = OTP_APPLICATION + ".LoginOtpOperations";
        assertOwnedType(AUTH + "api.security", "RefreshTokenCookie", true);
        for (JavaClass origin : PRODUCTION_CLASSES) {
            for (var call : origin.getMethodCallsFromSelf()) {
                if (call.getTargetOwner().getName().equals(boundary)) {
                    String name = call.getTarget().getName();
                    if (name.equals("complete")) {
                        assertThat(origin.getName()).as(call.getDescription()).isEqualTo(completion);
                    } else if (name.equals("issue") || name.equals("resend")) {
                        assertThat(origin.getName()).as(call.getDescription())
                                .isEqualTo(login + ".LoginInitiationService");
                    }
                }
                if (call.getTargetOwner().getName().equals(OTP_APPLICATION + ".OtpChallengeVerifier")
                        && call.getTarget().getName().equals("verifyLoginForCompletion")) {
                    assertThat(origin.getName()).as(call.getDescription()).isEqualTo(boundary);
                }
            }
        }
    }

    @Test
    void adminProvisioningProofUsesOnlyTheBoundWorkflow() {
        String operations = OTP_APPLICATION + ".ProvisioningStepUpOperations";
        String controller = AUTH + "api.provisioning.ProvisioningStepUpController";
        assertExclusiveCaller(OTP_APPLICATION + ".OtpChallengeConsumer", "consumeVerifiedProvisioning", operations);
        assertExclusiveCaller(operations, "executeAuthorized", AUTH + "application.provisioning.EmployeeProvisioning");
        assertExclusiveCaller(operations, "admitSubmission", AUTH + "application.provisioning.EmployeeProvisioning");
        assertExclusiveCaller(operations, "start", controller);
        assertExclusiveCaller(operations, "verify", controller);
        assertExclusiveCaller(operations, "resend", controller);
        String passwords = OTP_APPLICATION + ".PasswordChangeOperations";
        String employeePasswordController = AUTH + "api.password.EmployeePasswordChangeController";
        assertExclusiveCaller(passwords, "verifyEmployee", employeePasswordController);
        assertExclusiveCaller(passwords, "changeEmployee", employeePasswordController);
    }

    @Test
    void customerEmailChangesUseOnlyTheGuardedEntryPoints() {
        String application = OTP_APPLICATION + ".OtpChallengeApplicationService";
        String completion = OTP_APPLICATION + ".CustomerEmailChangeCompletion";
        String emailController = AUTH + "api.email.CustomerEmailChangeController";
        String challengeController = AUTH + "api.otp.OtpChallengeController";
        String customerIdentities = "com.apexbank.modules.customer.application.identity.CustomerIdentityService";

        assertExclusiveCaller(application, "startEmailChange", emailController);
        assertExclusiveCaller(application, "completeEmailChange", emailController);
        assertExclusiveCaller(application, "verifyWithEmailChange", challengeController);
        assertExclusiveCaller(application, "resendWithEmailChange", challengeController);
        assertExclusiveCaller(customerIdentities, "replaceLockedPrimaryEmail", completion);
        assertExclusiveCaller(OTP_APPLICATION + ".OtpChallengeConsumer", "consumeVerifiedNewEmail", completion);
    }

    @Test
    void telegramLinkageUsesOnlyTheGuardedEntryPoints() {
        String telegram = OTP_APPLICATION + ".CustomerTelegramLink";
        String controller = AUTH + "api.telegram.CustomerTelegramController";
        for (String method : List.of("start", "begin", "verify", "unlink")) {
            assertExclusiveCaller(telegram, method, controller);
        }
        assertExclusiveCaller(OTP_APPLICATION + ".OtpChallengeConsumer", "consumeVerifiedTelegram",
                OTP_APPLICATION + ".TelegramOtp");
        assertExclusiveCaller(OTP_APPLICATION + ".TelegramPolling", "poll", telegram);
    }

    private static void assertExclusiveCaller(String target, String method, String... expectedCallers) {
        var callers = PRODUCTION_CLASSES.stream()
                .filter(origin -> origin.getMethodCallsFromSelf().stream().anyMatch(call ->
                        call.getTargetOwner().getName().equals(target) && call.getTarget().getName().equals(method)))
                .map(JavaClass::getName)
                .toList();

        assertThat(callers).as("Callers of %s.%s", target, method).containsExactlyInAnyOrder(expectedCallers);
    }

    private static boolean isEmployeePrivilegedOtpBoundary(JavaClass origin) {
        return origin.getName().equals(OTP_APPLICATION + ".ProvisioningStepUpOperations")
                || origin.getName().equals(OTP_APPLICATION + ".PasswordChangeOperations")
                || origin.getName().equals(OTP_APPLICATION + ".PasswordChangeOperations$CredentialEvidence");
    }

    private static boolean isEmployeeCurrentPasswordVerification(JavaClass target, String login) {
        return target.getName().equals(login + ".EmployeeCurrentPasswordVerification")
                || target.getName().equals(login + ".EmployeeCurrentPasswordVerification$Evidence");
    }

    private static boolean isLoginOtpBoundary(JavaClass type) {
        return type.getName().equals(OTP_APPLICATION + ".LoginOtpOperations")
                || type.getName().equals(OTP_APPLICATION + ".LoginOtpOperations$Challenge")
                 || type.getName().equals(OTP_APPLICATION + ".LoginOtpOperations$CompletionIdentity");
    }

	private static boolean inPackageTree(JavaClass type, String pkg) {
		return type.getPackageName().equals(pkg) || type.getPackageName().startsWith(pkg + ".");
	}

	private static boolean isRegistrationOtpBoundary(JavaClass type) {
		return type.getName().equals(REGISTRATION_OTP_BOUNDARY)
				|| type.getName().startsWith(REGISTRATION_OTP_BOUNDARY + "$");
	}

	private static void assertOwnedType(String pkg, String name, Boolean publicType) {
		var matches = new java.util.ArrayList<JavaClass>();
		for (JavaClass type : PRODUCTION_CLASSES) {
			if (type.getSimpleName().equals(name)) matches.add(type);
		}
		assertThat(matches).as("Exactly one production type named %s", name).hasSize(1);
		JavaClass type = matches.getFirst();
		assertThat(type.getPackageName()).as(name).isEqualTo(pkg);
		if (publicType != null) {
			assertThat(type.getModifiers().contains(JavaModifier.PUBLIC)).as(name + " visibility").isEqualTo(publicType);
		}
	}
}
