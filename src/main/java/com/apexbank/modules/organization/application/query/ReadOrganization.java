package com.apexbank.modules.organization.application.query;

import com.apexbank.modules.auth.application.identity.CurrentIdentityService;
import com.apexbank.modules.organization.application.query.OrganizationQueries.AssignmentQuery;
import com.apexbank.modules.organization.application.query.OrganizationQueries.BranchQuery;
import com.apexbank.modules.organization.application.query.OrganizationQueries.ManagerQuery;
import com.apexbank.modules.organization.application.query.OrganizationViews.BranchAssignment;
import com.apexbank.modules.organization.application.query.OrganizationViews.BranchView;
import com.apexbank.modules.organization.application.query.OrganizationViews.CurrentManager;
import com.apexbank.modules.organization.application.query.OrganizationViews.ManagerAssignment;
import com.apexbank.modules.organization.application.query.OrganizationViews.ManagerView;
import com.apexbank.modules.organization.application.query.OrganizationViews.Page;
import com.apexbank.modules.organization.infrastructure.persistence.BranchLifecycleStore;
import com.apexbank.modules.organization.infrastructure.persistence.OrganizationReadStore;
import com.apexbank.shared.exception.ApexBankException;
import com.apexbank.shared.security.AuthenticatedIdentity;
import java.util.UUID;
import lombok.RequiredArgsConstructor;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Transactional;

@Service
@RequiredArgsConstructor
@Transactional(readOnly = true, isolation = Isolation.REPEATABLE_READ)
public class ReadOrganization {
    private final CurrentIdentityService identities;
    private final OrganizationReadStore reads;
    private final BranchLifecycleStore lifecycle;

    public Page<BranchView> branches(AuthenticatedIdentity admin, BranchQuery query) {
        identities.requireEligibleAdmin(admin);
        return reads.listBranches(query);
    }

    public BranchView branch(AuthenticatedIdentity admin, UUID branchId) {
        identities.requireEligibleAdmin(admin);
        return reads.findBranch(branchId).orElseThrow(ReadOrganization::branchNotFound);
    }

    public CurrentManager currentManager(AuthenticatedIdentity admin, UUID branchId) {
        return new CurrentManager(branch(admin, branchId).currentManager());
    }

    public Page<BranchAssignment> branchAssignments(AuthenticatedIdentity admin, UUID branchId, AssignmentQuery query) {
        identities.requireEligibleAdmin(admin);
        if (!lifecycle.branchExists(branchId)) {
            throw branchNotFound();
        }
        return reads.branchAssignments(branchId, query);
    }

    public Page<ManagerView> managers(AuthenticatedIdentity admin, ManagerQuery query) {
        identities.requireEligibleAdmin(admin);
        return reads.listManagers(query);
    }

    public ManagerView manager(AuthenticatedIdentity admin, UUID managerId) {
        identities.requireEligibleAdmin(admin);
        return reads.findManager(managerId).orElseThrow(ReadOrganization::managerNotFound);
    }

    public Page<ManagerAssignment> managerAssignments(AuthenticatedIdentity admin, UUID managerId, AssignmentQuery query) {
        identities.requireEligibleAdmin(admin);
        if (!reads.managerExists(managerId)) {
            throw managerNotFound();
        }
        return reads.managerAssignments(managerId, query);
    }

    private static ApexBankException branchNotFound() {
        return new ApexBankException("BRANCH_NOT_FOUND", HttpStatus.NOT_FOUND, "Branch not found.");
    }

    private static ApexBankException managerNotFound() {
        return new ApexBankException("MANAGER_NOT_FOUND", HttpStatus.NOT_FOUND, "Manager not found.");
    }
}
