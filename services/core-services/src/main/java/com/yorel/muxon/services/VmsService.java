/*
 * Copyright 2026 Yorel.
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *     http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */
package com.yorel.muxon.services;

import com.yorel.muxon.api.enums.JobStatus;
import com.yorel.muxon.api.enums.JobType;
import com.yorel.muxon.api.enums.QueueStatus;
import com.yorel.muxon.api.model.ComputeSpec;
import com.yorel.muxon.api.model.DiskSpec;
import com.yorel.muxon.api.model.EntityType;
import com.yorel.muxon.api.model.NicSpec;
import com.yorel.muxon.api.model.StorageSpec;
import com.yorel.muxon.api.model.Vm;
import com.yorel.muxon.api.model.VmAction;
import com.yorel.muxon.api.model.VmConsoleResponse;
import com.yorel.muxon.api.model.VmCreateRequest;
import com.yorel.muxon.api.model.VmCreateResponse;
import com.yorel.muxon.api.model.VmCustomizationSpec;
import com.yorel.muxon.api.model.VmIsoAttachRequest;
import com.yorel.muxon.api.model.VmIsoDetachRequest;
import com.yorel.muxon.api.model.VmJob;
import com.yorel.muxon.api.model.VmListResponse;
import com.yorel.muxon.api.model.VmOperationResponse;
import com.yorel.muxon.api.model.VmPowerState;
import com.yorel.muxon.api.model.VmPublishTemplateRequest;
import com.yorel.muxon.api.model.VmPublishTemplateResponse;
import com.yorel.muxon.api.model.VmSpec;
import com.yorel.muxon.api.model.VmStatus;
import com.yorel.muxon.api.model.VmTemplateDiskSpec;
import com.yorel.muxon.api.model.VmTemplateSpec;
import com.yorel.muxon.api.model.VmUpdateRequest;
import com.yorel.muxon.api.util.LinkUtil;
import com.yorel.muxon.auth.AuthorizationService;
import com.yorel.muxon.auth.Permission;
import com.yorel.muxon.auth.UserPrincipal;
import com.yorel.muxon.common.Constants;
import com.yorel.muxon.common.EntityNotFoundException;
import com.yorel.muxon.config.MuxonConsoleProperties;
import com.yorel.muxon.customization.model.InstallSpec;
import com.yorel.muxon.db.model.ConsoleSessionConsoleType;
import com.yorel.muxon.db.model.ConsoleSessionEntity;
import com.yorel.muxon.db.model.ConsoleSessionStatus;
import com.yorel.muxon.db.model.ContentItemEntity;
import com.yorel.muxon.db.model.ContentLibraryEntity;
import com.yorel.muxon.db.model.QueueEntryEntity;
import com.yorel.muxon.db.model.SystemSettingsEntity;
import com.yorel.muxon.db.model.TenantDatacenterGrantEntity;
import com.yorel.muxon.db.model.UserRoleBindingViewEntity;
import com.yorel.muxon.db.model.VmEntity;
import com.yorel.muxon.db.repository.ConsoleSessionRepository;
import com.yorel.muxon.db.repository.ContentItemRepository;
import com.yorel.muxon.db.repository.ContentLibraryRepository;
import com.yorel.muxon.db.repository.IdpUserRepository;
import com.yorel.muxon.db.repository.JobRepository;
import com.yorel.muxon.db.repository.QueueEntryRepository;
import com.yorel.muxon.db.repository.SecurityGroupRepository;
import com.yorel.muxon.db.repository.StackRepository;
import com.yorel.muxon.db.repository.SubnetRepository;
import com.yorel.muxon.db.repository.SystemSettingsRepository;
import com.yorel.muxon.db.repository.TenantDatacenterGrantRepository;
import com.yorel.muxon.db.repository.UserRoleBindingViewRepository;
import com.yorel.muxon.db.repository.VmRepository;
import com.yorel.muxon.db.resolver.TransactionalGrantProviderResolver;
import com.yorel.muxon.grpc.workflow.v1.AttachIsoVMRequest;
import com.yorel.muxon.grpc.workflow.v1.CreateVMRequest;
import com.yorel.muxon.grpc.workflow.v1.DeleteVMRequest;
import com.yorel.muxon.grpc.workflow.v1.DetachIsoVMRequest;
import com.yorel.muxon.grpc.workflow.v1.JobResponse;
import com.yorel.muxon.grpc.workflow.v1.PowerOffVMRequest;
import com.yorel.muxon.grpc.workflow.v1.PowerOnVMRequest;
import com.yorel.muxon.grpc.workflow.v1.PublishVMTemplateRequest;
import com.yorel.muxon.grpc.workflow.v1.RestartVMRequest;
import com.yorel.muxon.grpc.workflow.v1.ResumeVMRequest;
import com.yorel.muxon.grpc.workflow.v1.SuspendVMRequest;
import com.yorel.muxon.grpc.workflow.v1.VMWorkflowServiceGrpc;
import com.yorel.muxon.providers.VmConsoleType;
import com.yorel.muxon.providers.VmDiskSize;
import com.yorel.muxon.services.actions.VmActions;
import com.yorel.muxon.services.approval.Approvals;
import com.yorel.muxon.services.approval.GovernedChange;
import com.yorel.muxon.services.backup.VmBackups;
import com.yorel.muxon.services.content.ContentLibraryProviderPathBuilder;
import com.yorel.muxon.services.content.ContentLibraryService;
import com.yorel.muxon.services.leases.LeaseService;
import com.yorel.muxon.services.leases.LeaseTarget;
import com.yorel.muxon.services.moves.VmMoveJobs;
import com.yorel.muxon.services.placement.VmPlacement;
import com.yorel.muxon.services.storage.DefaultStorageClassService;
import com.yorel.muxon.services.storage.StorageClassValidationService;
import com.yorel.muxon.spi.queue.CommandMessage;
import com.yorel.muxon.spi.queue.CommandQueue;
import com.yorel.muxon.spi.queue.VmConsoleResolvePayloadKeys;
import com.yorel.muxon.spi.queue.VmQueueCommands;
import com.yorel.muxon.web.exceptions.PermissionDeniedException;
import jakarta.annotation.PostConstruct;
import jakarta.persistence.EntityManager;
import jakarta.persistence.PersistenceContext;
import java.math.BigInteger;
import java.net.URI;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.security.SecureRandom;
import java.time.Instant;
import java.time.ZoneOffset;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.function.Consumer;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.PageRequest;
import org.springframework.data.domain.Pageable;
import org.springframework.data.domain.Sort;
import org.springframework.http.HttpStatusCode;
import org.springframework.security.access.AccessDeniedException;
import org.springframework.security.core.Authentication;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.web.server.ResponseStatusException;
import tools.jackson.core.JacksonException;
import tools.jackson.databind.ObjectMapper;

@Service
public class VmsService {

  private static final Logger log = LoggerFactory.getLogger(VmsService.class);

  @Autowired private VmRepository vmRepository;
  @Autowired private VmRelatedDataService vmRelatedDataService;
  @Autowired private InfrastructureAccess infrastructureAccess;
  @Autowired private OperationErrorText operationErrorText;
  @Autowired private ComputeProfileService computeProfileService;
  @Autowired private TenantDatacenterGrantRepository tenantDatacenterGrantRepository;
  @Autowired private TenantQuotaService tenantQuotaService;
  @Autowired private StorageClassValidationService storageClassValidationService;
  @Autowired private DefaultStorageClassService defaultStorageClasses;
  @Autowired private CommandQueue commandQueue; // kept for console-resolve polling flow
  @Autowired private JobRepository jobRepository;

  @Autowired private VMWorkflowServiceGrpc.VMWorkflowServiceBlockingStub vmWorkflowStub;
  @Autowired private UserRoleBindingViewRepository userRoleBindingViewRepository;
  @Autowired private IdpUserRepository idpUserRepository;
  @Autowired private ContentItemRepository contentItemRepository;
  @Autowired private ContentLibraryRepository contentLibraryRepository;

  @Autowired private ContentLibraryProviderPathBuilder contentLibraryProviderPathBuilder;

  @Autowired private ContentLibraryService contentLibraryService;

  @Autowired private AuthorizationService authorizationService;

  @Autowired private ObjectMapper objectMapper;

  @Autowired private QueueEntryRepository queueEntryRepository;

  @Autowired private PlatformTransactionManager transactionManager;

  @Autowired private ConsoleSessionRepository consoleSessionRepository;

  @Autowired private CustomizationSecretService customizationSecretService;

  @Autowired(required = false)
  private com.yorel.muxon.db.repository.NodeRepository nodeRepository;

  @Autowired private SystemSettingsRepository systemSettingsRepository;

  @Autowired private MuxonConsoleProperties muxonConsoleProperties;

  @Autowired private SubnetRbacService subnetRbacService;
  @Autowired private StackRepository stackRepository;
  @Autowired private SubnetRepository subnetRepository;
  @Autowired private SecurityGroupRepository securityGroupRepository;

  @Autowired private TransactionalGrantProviderResolver grantProviderResolver;

  @Autowired private LeaseService leaseService;

  @Autowired private VmMoveJobs moveJobs;

  @Autowired private AuditService auditService;

  @PersistenceContext private EntityManager entityManager;

  private Approvals approvals = Approvals.NONE;

  @Autowired
  void setApprovals(Approvals approvals) {
    this.approvals = approvals;
  }

  private VmBackups backups = VmBackups.NONE;

  @Autowired
  void setBackups(VmBackups backups) {
    this.backups = backups;
  }

  private VmPlacement placement = VmPlacement.NONE;

  @Autowired
  void setPlacement(VmPlacement placement) {
    this.placement = placement;
  }

  private VmActions actions = VmActions.NONE;

  @Autowired
  void setActions(VmActions actions) {
    this.actions = actions;
  }

  /**
   * Each console-resolve poll runs in {@link TransactionDefinition#PROPAGATION_REQUIRES_NEW} so
   * {@code findById} hits the database with a fresh persistence context. Otherwise
   * Open-Session-in-View (or a single long-lived persistence context) can return the same managed
   * {@link QueueEntryEntity} from the first read while the orchestrator updates the row.
   */
  private TransactionTemplate queueEntryPollReadTemplate;

  @PostConstruct
  void initQueueEntryPollReadTemplate() {
    queueEntryPollReadTemplate = new TransactionTemplate(transactionManager);
    queueEntryPollReadTemplate.setPropagationBehavior(
        TransactionDefinition.PROPAGATION_REQUIRES_NEW);
    queueEntryPollReadTemplate.setReadOnly(true);
  }

  /** A checked VM that is not saved yet, or saved and not dispatched yet. */
  public record NewVm(
      VmEntity entity, VmSpec spec, VmCreateRequest request, Instant expiresAt, UUID datacenterId) {

    public GovernedChange.VmChange change() {
      return new GovernedChange.VmChange(entity.getName(), null, spec, request.getContentItemId());
    }
  }

  public VmCreateResponse createVm(UUID tenantId, VmCreateRequest request) {
    // Preparing the VM fills in the request, and the rules need it as it was sent.
    Object original = objectMapper.valueToTree(request);
    NewVm vm = prepareVm(tenantId, request);
    UUID grantId = vm.entity().getTenantDatacenterGrantId();
    // Check the grant's limits and save the VM in one transaction, committed before dispatch so the
    // orchestrator can read the row.
    new TransactionTemplate(transactionManager)
        .executeWithoutResult(
            status -> {
              tenantQuotaService.checkVmFits(grantId, vm.spec());
              requireFreeNames(grantId, List.of(vm.entity().getName()));
              approvals.admit(
                  new GovernedChange(
                      GovernedChange.Kind.VM_CREATE,
                      tenantId,
                      grantId,
                      null,
                      vm.entity().getName(),
                      List.of(vm.change()),
                      null,
                      original,
                      request.getApprovalNote()));
              save(tenantId, vm);
              placement.check(grantId, List.of(vm.entity().getId()), true);
            });
    return dispatchCreate(tenantId, vm);
  }

  /**
   * Checks several new VMs of one grant and saves them, all or none. The caller's transaction must
   * commit before it passes each of them to {@link #dispatchCreate}. The caller also asks {@link
   * Approvals} about all of them together.
   */
  @Transactional(propagation = Propagation.MANDATORY)
  public List<NewVm> saveVms(UUID tenantId, UUID grantId, List<VmCreateRequest> requests) {
    List<NewVm> vms = requests.stream().map(request -> prepareVm(tenantId, request)).toList();
    tenantQuotaService.checkVmsFit(grantId, vms.stream().map(NewVm::spec).toList());
    requireFreeNames(grantId, vms.stream().map(vm -> vm.entity().getName()).toList());
    vms.forEach(vm -> save(tenantId, vm));
    placement.check(grantId, vms.stream().map(vm -> vm.entity().getId()).toList(), true);
    return vms;
  }

  /** The VMs that these requests would create, with profile and template applied. */
  @Transactional(readOnly = true)
  public List<GovernedChange.VmChange> preview(UUID tenantId, List<VmCreateRequest> requests) {
    return requests.stream().map(request -> prepareVm(tenantId, request).change()).toList();
  }

  private void save(UUID tenantId, NewVm vm) {
    vmRepository.save(vm.entity());
    leaseService.created(LeaseTarget.vm(vm.entity().getId(), tenantId), vm.expiresAt());
    // The edition can point to the row in the same transaction.
    vmRepository.flush();
    placement.created(vm.datacenterId(), vm.entity().getId(), vm.spec());
    backups.created(tenantId, vm.entity().getId(), vm.request().getBackupPolicyId());
  }

  void requireFreeNames(UUID grantId, List<String> names) {
    List<String> used = vmRepository.findNamesInUse(grantId, names);
    if (!used.isEmpty()) {
      throw new IllegalStateException(
          "The datacenter already has a VM named " + String.join(", ", used));
    }
  }

  /** Gives a new VM the default class of its datacenter if it names none. */
  void fillInStorageClass(TenantDatacenterGrantEntity grant, VmSpec spec) {
    defaultStorageClasses.fillIn(grant, spec);
  }

  private NewVm prepareVm(UUID tenantId, VmCreateRequest request) {
    TenantDatacenterGrantEntity grant =
        tenantDatacenterGrantRepository
            .findByIdAndTenant_Id(request.getTenantDatacenterGrantId(), tenantId)
            .orElseThrow(() -> new EntityNotFoundException("Tenant datacenter grant not found"));

    InstallSpec install = InstallRequests.from(request);
    boolean usesCl =
        request.getContentItemId() != null
            || install != null
            || (request.getIsoContentItemIds() != null
                && !request.getIsoContentItemIds().isEmpty());
    if (log.isDebugEnabled()) {
      log.debug(
          "VM create request: tenantId={}, grantId={}, name={}, usesContentLibrary={}, "
              + "templateContentItemId={}, isoContentItemCount={}",
          tenantId,
          request.getTenantDatacenterGrantId(),
          request.getName(),
          usesCl,
          request.getContentItemId(),
          request.getIsoContentItemIds() != null ? request.getIsoContentItemIds().size() : 0);
    }
    if (usesCl) {
      requireContentLibraryRead(tenantId);
    }

    ContentItemEntity tpl = null;
    if (request.getContentItemId() != null) {
      tpl =
          contentItemRepository
              .findById(request.getContentItemId())
              .orElseThrow(
                  () ->
                      new EntityNotFoundException(
                          "Content item not found: " + request.getContentItemId()));
      assertContentItemReadableByTenant(tenantId, tpl);
      if (!"vm_template".equalsIgnoreCase(tpl.getContentType())) {
        throw new IllegalArgumentException("content_item_id must reference a vm_template item");
      }
      if (!"available".equalsIgnoreCase(tpl.getContentStatus())) {
        throw new IllegalArgumentException(
            "Template content item must be available in the content store before VM create");
      }
    }

    List<UUID> isoIds = request.getIsoContentItemIds();
    if (isoIds != null) {
      for (UUID isoId : isoIds) {
        requireAvailableIso(tenantId, isoId, "iso_content_item_ids");
      }
    }

    if (install != null) {
      requireAvailableIso(tenantId, install.isoItemId(), "install_iso_content_item_id");
    }

    List<NicSpec> nics =
        request.getSpec() != null && request.getSpec().getNetwork() != null
            ? request.getSpec().getNetwork().getNics()
            : null;
    validatePlacement(tenantId, grant.getId(), request.getStackId(), nics);
    UUID subnetId = nics == null || nics.isEmpty() ? null : nics.get(0).getSubnetId();
    Instant expiresAt =
        leaseService.expiryOfNewVm(
            tenantId,
            request.getStackId(),
            request.getExpiresAt() == null ? null : request.getExpiresAt().toInstant());

    // Create VM entity
    VmEntity vm = new VmEntity();
    vm.setTenantDatacenterGrantId(grant.getId());
    vm.setName(request.getName());
    vm.setDescription(request.getDescription());
    VmSpec finalSpec = request.getSpec();
    VmDevices.clearServerFields(finalSpec);
    if (request.getComputeProfileId() != null) {
      if (finalSpec == null) {
        finalSpec = new VmSpec();
      }
      finalSpec.setCompute(
          computeProfileService.applyProfile(
              request.getComputeProfileId(), grant.getId(), finalSpec.getCompute()));
      if (finalSpec.getDevices() == null || finalSpec.getDevices().isEmpty()) {
        finalSpec.setDevices(
            computeProfileService.devicesOf(request.getComputeProfileId(), grant.getId()));
      }
    }
    if (tpl != null) {
      finalSpec = mergeTemplateIntoVmSpec(tpl, finalSpec);
    }
    requireComputeSize(finalSpec);
    requireDiskCount(finalSpec);
    fillInStorageClass(grant, finalSpec);
    requireAllowedStorageClasses(tenantId, grant, finalSpec);
    placement.prepare(
        tenantId,
        grant.getId(),
        grant.getDatacenter().getId(),
        request.getPlacementGroupId(),
        finalSpec,
        vm);
    vm.setSpec(vmSpecToJson(finalSpec));
    if (request.getMoveWhileRunning() != null) {
      requireMovableWhileRunning(vm, request.getMoveWhileRunning());
      vm.setMoveWhileRunning(request.getMoveWhileRunning());
    }
    vm.setStatus(com.yorel.muxon.api.enums.VmStatus.PENDING);
    vm.setPowerState(com.yorel.muxon.api.enums.VmPowerState.UNKNOWN);
    vm.setCreatedAt(Instant.now());
    vm.setUpdatedAt(Instant.now());
    vm.setMetadata(request.getMetadata());
    vm.setTags(request.getTags());
    vm.setContentItemId(request.getContentItemId());
    vm.setStackId(request.getStackId());
    vm.setSubnetId(subnetId);
    if (isoIds != null && !isoIds.isEmpty()) {
      vm.setAttachedIsoItemIds(new ArrayList<>(new LinkedHashSet<>(isoIds)));
    }

    if (install != null) {
      vm.setInstall(objectMapper.writeValueAsString(install));
      if (install.answerFile() != null) {
        vm.setCustomizationStatus(pendingCustomizationStatus());
      }
    }

    // Validate + deep-merge the customization spec
    if (request.getCustomization() != null) {
      validateCustomizationSpec(request.getCustomization(), tpl);
    }

    // Persist the customization spec (secrets will be encrypted before saving)
    if (request.getCustomization() != null) {
      try {
        // Stamp osFamily from template if available
        if (tpl != null && tpl.getTemplateSpec() != null) {
          Object meta = tpl.getTemplateSpec().get("metadata");
          if (meta instanceof java.util.Map<?, ?> metaMap) {
            Object osFamily = metaMap.get("osFamily");
            if (osFamily != null && request.getCustomization().getOsFamily() == null) {
              var parsed =
                  VmCustomizationSpec.OsFamilyEnum.fromValue(
                      osFamily.toString().trim().toLowerCase());
              if (parsed != null) {
                request.getCustomization().setOsFamily(parsed);
              }
            }
          }
        }
        String rawJson = objectMapper.writeValueAsString(request.getCustomization());
        String encryptedJson = customizationSecretService.encryptSecrets(rawJson);
        log.debug(
            "Persisting customization for VM {}: {}",
            vm.getId(),
            customizationSecretService.redactForLog(rawJson));
        vm.setCustomization(encryptedJson);
        vm.setCustomizationStatus(pendingCustomizationStatus());
      } catch (Exception e) {
        throw new IllegalStateException("Failed to serialize customization spec", e);
      }
    }

    return new NewVm(vm, finalSpec, request, expiresAt, grant.getDatacenter().getId());
  }

  /** Starts the creation of a saved VM. Marks the VM as failed if that is not possible. */
  public VmCreateResponse dispatchCreate(UUID tenantId, NewVm vm) {
    VmEntity saved = vm.entity();
    // Dispatch VM creation workflow to orchestrator via gRPC
    CreateVMRequest grpcRequest = buildGrpcCreateRequest(saved, vm.request());
    if (log.isDebugEnabled()) {
      log.debug(
          "VM create dispatch gRPC: vmId={}, correlationId={}, grantId={}, specJsonChars={}, "
              + "isoIdsInGrpc={}",
          saved.getId(),
          grpcRequest.getCorrelationId(),
          grpcRequest.getTenantDatacenterGrantId(),
          grpcRequest.getSpecJson() != null ? grpcRequest.getSpecJson().length() : 0,
          grpcRequest.getIsoContentIdsList().size());
    }
    JobResponse jobResponse;
    try {
      jobResponse = vmWorkflowStub.createVM(grpcRequest);
    } catch (RuntimeException e) {
      // Do not leave the VM PENDING, where it would hold the tenant's quota indefinitely.
      new TransactionTemplate(transactionManager)
          .executeWithoutResult(status -> vmRepository.markCreateDispatchFailed(saved.getId()));
      throw e;
    }
    log.debug(
        "VM create orchestrator accepted: vmId={}, jobId={}",
        saved.getId(),
        jobResponse.getJobId());

    VmCreateResponse response = new VmCreateResponse();
    response.setId(saved.getId());
    response.setName(saved.getName());
    response.setStatus(VmStatus.valueOf(saved.getStatus().name()));
    response.setMessage("VM creation initiated — job: " + jobResponse.getJobId());
    response.setCreatedAt(saved.getCreatedAt().atOffset(ZoneOffset.UTC));
    response.setJob(toVmJob(tenantId, saved, jobResponse));
    return response;
  }

  /**
   * Checks that the stack, subnets and security groups of a new VM are usable in its grant. Without
   * this, a caller could name another tenant's network by ID.
   */
  void validatePlacement(UUID tenantId, UUID grantId, UUID stackId, List<NicSpec> nics) {
    if (stackId != null
        && !stackRepository.existsByIdAndTenantDatacenterGrantId(stackId, grantId)) {
      throw unprocessable("Stack " + stackId + " does not belong to the VM's datacenter grant");
    }
    if (nics == null) {
      return;
    }
    for (NicSpec nic : nics) {
      UUID subnetId = nic.getSubnetId();
      if (subnetId != null) {
        if (!subnetRepository.belongsToGrant(subnetId, grantId)) {
          throw unprocessable(
              "Subnet " + subnetId + " does not belong to the VM's datacenter grant");
        }
        if (!subnetRbacService.canAttach(subnetId, tenantId, stackId)) {
          throw new PermissionDeniedException(
              "Stack/user does not have ATTACH permission on subnet " + subnetId);
        }
      }
      Set<UUID> groupIds =
          nic.getSecurityGroupIds() == null ? Set.of() : new HashSet<>(nic.getSecurityGroupIds());
      if (!groupIds.isEmpty()
          && (subnetId == null
              || securityGroupRepository.countInVpcOfSubnet(groupIds, subnetId)
                  != groupIds.size())) {
        throw unprocessable("Security groups must belong to the VPC of the network card's subnet");
      }
    }
  }

  /**
   * Checks the VM's storage classes against its grant. The tenant must be able to use every class
   * the VM names. Where the grant limits storage by class, every disk must have a class, or it
   * would count toward none of those limits.
   */
  void requireAllowedStorageClasses(UUID tenantId, TenantDatacenterGrantEntity grant, VmSpec spec) {
    StorageSpec storage = spec.getStorage();
    String defaultClass = storage == null ? null : storage.getVmStorageClass();
    List<DiskSpec> disks =
        storage == null || storage.getDisks() == null ? List.of() : storage.getDisks();

    Object classLimits =
        grant.getLimits() == null ? null : grant.getLimits().get("storageClassLimitsGb");
    boolean limitsByClass = classLimits instanceof Map<?, ?> map && !map.isEmpty();
    // A VM sent without disks still gets one from the provider.
    if (limitsByClass
        && (disks.isEmpty()
            || (isBlank(defaultClass)
                && disks.stream().anyMatch(disk -> isBlank(disk.getStorageClass()))))) {
      throw unprocessable(
          "This tenant has storage limits by class. Give the VM at least one disk, and set a"
              + " storage class on every disk or a default storage class for the VM.");
    }

    Set<String> requested = new LinkedHashSet<>();
    requested.add(defaultClass);
    disks.forEach(disk -> requested.add(disk.getStorageClass()));
    requested.removeIf(VmsService::isBlank);
    if (requested.isEmpty()) {
      return;
    }
    requested.removeAll(
        storageClassValidationService.getEffectiveStorageClasses(
            tenantId, grant.getDatacenter().getId()));
    if (!requested.isEmpty()) {
      throw unprocessable(
          "Storage classes not available to this tenant in the datacenter: "
              + String.join(", ", requested));
    }
  }

  private static boolean isBlank(String value) {
    return value == null || value.isBlank();
  }

  private static ResponseStatusException unprocessable(String message) {
    return new ResponseStatusException(HttpStatusCode.valueOf(422), message);
  }

  private static VmJob toVmJob(UUID tenantId, VmEntity vm, JobResponse job) {
    String tenantPath = "/api/v1/tenants/" + tenantId;
    return new VmJob()
        .id(UUID.fromString(job.getJobId()))
        .jobType(job.getJobType())
        .status(VmJob.StatusEnum.fromValue(job.getStatus()))
        .entityId(vm.getId())
        .entityType(job.getEntityType())
        .entityName(vm.getName())
        .createdAt(
            job.getCreatedAt().isBlank()
                ? null
                : Instant.parse(job.getCreatedAt()).atOffset(ZoneOffset.UTC))
        .links(
            List.of(
                LinkUtil.self(tenantPath + "/jobs/" + job.getJobId()),
                LinkUtil.custom(
                    "vm", tenantPath + "/vms/" + vm.getId(), "GET", "View VM", true, null)));
  }

  public VmListResponse listVms(
      UUID tenantId,
      Integer page,
      Integer perPage,
      VmStatus status,
      UUID tenantDatacenterGrantId,
      String tags,
      String sort,
      String order) {
    Sort sortSpec = vmListSort(sort, order);
    Pageable pageable = PageRequest.of(page - 1, perPage, sortSpec);
    Page<VmEntity> entityPage;
    if (tenantDatacenterGrantId != null) {
      tenantDatacenterGrantRepository
          .findByIdAndTenant_Id(tenantDatacenterGrantId, tenantId)
          .orElseThrow(() -> new EntityNotFoundException("Tenant datacenter grant not found"));
      entityPage = vmRepository.findByTenantDatacenterGrantId(tenantDatacenterGrantId, pageable);
    } else {
      entityPage = vmRepository.findAllByTenantId(tenantId, pageable);
    }

    if (status != null) {
      // entityPage = vmRepository.findByStatus(...);
    }

    return toListResponse(entityPage, page, perPage);
  }

  /** The VMs in a stack, newest first. Deleted VMs are no longer part of it. */
  public VmListResponse listStackVms(UUID stackId, int page, int perPage) {
    Pageable pageable = PageRequest.of(page - 1, perPage, vmListSort(null, null));
    return toListResponse(
        vmRepository.findByStackIdAndStatusNot(
            stackId, com.yorel.muxon.api.enums.VmStatus.DELETED, pageable),
        page,
        perPage);
  }

  private VmListResponse toListResponse(Page<VmEntity> entityPage, int page, int perPage) {
    boolean showsInfrastructure = infrastructureAccess.isAllowed();
    List<Vm> vms =
        entityPage.getContent().stream()
            .map(entity -> mapEntityToApi(entity, showsInfrastructure))
            .toList();
    vmRelatedDataService.addTo(vms);

    // Calculate total pages
    int totalPages = (int) Math.ceil((double) entityPage.getTotalElements() / perPage);

    VmListResponse response = new VmListResponse();
    response.setTotal((int) entityPage.getTotalElements());
    response.setPage(page);
    response.setPerPage(perPage);
    response.setTotalPages(totalPages);
    response.setItems(vms);
    return response;
  }

  public Vm getVm(UUID tenantId, UUID vmId) {
    return withRelatedData(requireVmForTenant(tenantId, vmId));
  }

  public Vm patchVm(UUID tenantId, UUID vmId, VmUpdateRequest request) {
    VmEntity vm = requireVmForTenant(tenantId, vmId);

    if (request.getDescription() != null) {
      vm.setDescription(request.getDescription());
    }
    if (request.getMetadata() != null) {
      vm.setMetadata(request.getMetadata());
    }
    if (request.getTags() != null) {
      vm.setTags(request.getTags());
    }
    if (request.getContentItemId() != null) {
      vm.setContentItemId(request.getContentItemId());
    }
    Boolean moveWhileRunning = request.getMoveWhileRunning();
    boolean marks = moveWhileRunning != null && moveWhileRunning != vm.isMoveWhileRunning();
    if (moveWhileRunning != null) {
      requirePermissionForTenant(tenantId, Permission.VM_MANAGE);
      requireMovableWhileRunning(vm, moveWhileRunning);
      if (marks && moveJobs.isMoving(vmId)) {
        throw beingMoved();
      }
      vm.setMoveWhileRunning(moveWhileRunning);
    }

    vm.setUpdatedAt(Instant.now());
    VmEntity saved = vmRepository.save(vm);
    if (marks) {
      auditMark(tenantId, saved);
    }

    return withRelatedData(saved);
  }

  /** A VM with devices of its server never moves while it runs, whatever anyone asks for. */
  private void requireMovableWhileRunning(VmEntity vm, boolean wanted) {
    if (wanted && VmSpecs.hasDevices(objectMapper.readTree(vm.getSpec()))) {
      throw new IllegalStateException(
          "This VM has devices of its server, such as a GPU, so it cannot be moved while it runs.");
    }
  }

  private void auditMark(UUID tenantId, VmEntity vm) {
    Authentication auth = SecurityContextHolder.getContext().getAuthentication();
    auditService.logAction(
        "vm:move-while-running",
        auth != null && auth.getPrincipal() instanceof UserPrincipal caller
            ? idpUserRepository.findByExternalId(caller.id()).stream().findFirst().orElse(null)
            : null,
        tenantDatacenterGrantRepository
            .findByIdAndTenant_Id(vm.getTenantDatacenterGrantId(), tenantId)
            .map(TenantDatacenterGrantEntity::getTenant)
            .orElse(null),
        vm.getId(),
        Map.of("name", vm.getName(), "moveWhileRunning", vm.isMoveWhileRunning()));
  }

  private Vm withRelatedData(VmEntity entity) {
    Vm vm = mapEntityToApi(entity, infrastructureAccess.isAllowed());
    vmRelatedDataService.addTo(List.of(vm));
    return vm;
  }

  public VmOperationResponse startVm(UUID tenantId, UUID vmId) {
    VmEntity vm = requireVmForTenant(tenantId, vmId);
    requireNoBackup(vm);
    if (vm.getStatus() != com.yorel.muxon.api.enums.VmStatus.STOPPED) {
      throw new IllegalStateException("VM must be stopped to start");
    }
    leaseService.requireNotExpired(vm);
    // The queue then starts the VM after the move, on its new server.
    moveJobs.startWaiting(vmId);
    PowerOnVMRequest grpc =
        PowerOnVMRequest.newBuilder()
            .setVmId(vm.getId().toString())
            .setExternalId(vm.getExternalId() != null ? vm.getExternalId() : "")
            .setGrantId(vm.getTenantDatacenterGrantId().toString())
            .build();
    log.debug(
        "VM start gRPC: vmId={}, grantId={}, externalIdSet={}",
        vmId,
        vm.getTenantDatacenterGrantId(),
        vm.getExternalId() != null && !vm.getExternalId().isBlank());
    JobResponse job = vmWorkflowStub.powerOnVM(grpc);
    return buildOperationResponse(job, "VM start initiated — job: ");
  }

  public VmOperationResponse stopVm(UUID tenantId, UUID vmId) {
    VmEntity vm = requireVmForTenant(tenantId, vmId);
    requireNoBackup(vm);
    if (vm.getStatus() != com.yorel.muxon.api.enums.VmStatus.ACTIVE) {
      throw new IllegalStateException("VM must be running to stop");
    }
    moveJobs.makeWay(vmId);
    log.debug(
        "VM stop gRPC: vmId={}, grantId={}, externalIdSet={}",
        vmId,
        vm.getTenantDatacenterGrantId(),
        vm.getExternalId() != null && !vm.getExternalId().isBlank());
    JobResponse job =
        vmWorkflowStub.powerOffVM(
            PowerOffVMRequest.newBuilder()
                .setVmId(vm.getId().toString())
                .setExternalId(vm.getExternalId() != null ? vm.getExternalId() : "")
                .setGrantId(vm.getTenantDatacenterGrantId().toString())
                .build());
    return buildOperationResponse(job, "VM stop initiated — job: ");
  }

  public VmOperationResponse restartVm(UUID tenantId, UUID vmId) {
    VmEntity vm = requireVmForTenant(tenantId, vmId);
    requireNoBackup(vm);
    leaseService.requireNotExpired(vm);
    moveJobs.makeWay(vmId);
    JobResponse job =
        vmWorkflowStub.restartVM(
            RestartVMRequest.newBuilder()
                .setVmId(vm.getId().toString())
                .setExternalId(vm.getExternalId() != null ? vm.getExternalId() : "")
                .setGrantId(vm.getTenantDatacenterGrantId().toString())
                .build());
    return buildOperationResponse(job, "VM restart initiated — job: ");
  }

  public VmOperationResponse suspendVm(UUID tenantId, UUID vmId) {
    VmEntity vm = requireVmForTenant(tenantId, vmId);
    requireNoTransfer(vm);
    if (vm.getStatus() != com.yorel.muxon.api.enums.VmStatus.ACTIVE) {
      throw new IllegalStateException("VM must be running to suspend");
    }
    if (VmSpecs.hasDevices(objectMapper.readTree(vm.getSpec()))) {
      throw new IllegalStateException(
          "This VM has devices of its server, such as a GPU, so it cannot be suspended. Stop it"
              + " instead.");
    }
    JobResponse job =
        vmWorkflowStub.suspendVM(
            SuspendVMRequest.newBuilder()
                .setVmId(vm.getId().toString())
                .setExternalId(vm.getExternalId() != null ? vm.getExternalId() : "")
                .setGrantId(vm.getTenantDatacenterGrantId().toString())
                .build());
    return buildOperationResponse(job, "VM suspend initiated — job: ");
  }

  public VmOperationResponse resumeVm(UUID tenantId, UUID vmId) {
    VmEntity vm = requireVmForTenant(tenantId, vmId);
    requireNoTransfer(vm);
    if (vm.getStatus() != com.yorel.muxon.api.enums.VmStatus.SUSPENDED) {
      throw new IllegalStateException("VM must be suspended to resume");
    }
    leaseService.requireNotExpired(vm);
    JobResponse job =
        vmWorkflowStub.resumeVM(
            ResumeVMRequest.newBuilder()
                .setVmId(vm.getId().toString())
                .setExternalId(vm.getExternalId() != null ? vm.getExternalId() : "")
                .setGrantId(vm.getTenantDatacenterGrantId().toString())
                .build());
    return buildOperationResponse(job, "VM resume initiated — job: ");
  }

  public VmOperationResponse deleteVm(UUID tenantId, UUID vmId) {
    VmEntity vm = requireVmForTenant(tenantId, vmId);
    if (vm.getStatus() == com.yorel.muxon.api.enums.VmStatus.DELETED) {
      throw new IllegalStateException("The VM is already deleted");
    }
    requireNoBackup(vm);
    actions.check(vm, VmAction.DELETE);
    moveJobs.giveUp(vmId);
    log.debug(
        "VM delete gRPC: vmId={}, grantId={}, externalIdSet={}",
        vmId,
        vm.getTenantDatacenterGrantId(),
        vm.getExternalId() != null && !vm.getExternalId().isBlank());
    JobResponse job =
        vmWorkflowStub.deleteVM(
            DeleteVMRequest.newBuilder()
                .setVmId(vm.getId().toString())
                .setExternalId(vm.getExternalId() != null ? vm.getExternalId() : "")
                .setGrantId(vm.getTenantDatacenterGrantId().toString())
                .build());
    return buildOperationResponse(job, "VM deletion initiated — job: ");
  }

  public VmConsoleResponse getVmConsole(UUID tenantId, UUID vmId) {
    log.info("VM console API: start tenantId={} vmId={}", tenantId, vmId);
    VmEntity vm = requireVmForTenant(tenantId, vmId);

    if (vm.getStatus() != com.yorel.muxon.api.enums.VmStatus.ACTIVE) {
      throw new IllegalStateException("VM must be running to access console");
    }
    UUID userId = getCurrentUserId();
    if (userId == null) {
      throw new AccessDeniedException("User identity is required to open a VM console");
    }

    TenantDatacenterGrantEntity grant =
        tenantDatacenterGrantRepository
            .findById(vm.getTenantDatacenterGrantId())
            .orElseThrow(() -> new EntityNotFoundException("Tenant datacenter grant not found"));
    UUID muxonTenantId = grant.getTenant().getId();
    if (!muxonTenantId.equals(tenantId)) {
      throw new AccessDeniedException("VM tenant mismatch");
    }

    // The hypervisor ticket behind a session works once and only for a few seconds, so every open
    // resolves a new one. The user's session row for this VM is then overwritten.
    Instant now = Instant.now();
    long active =
        consoleSessionRepository.countByUserIdAndStatusAndExpiresAtAfter(
            userId, ConsoleSessionStatus.ACTIVE, now);
    boolean replacesActive =
        consoleSessionRepository
            .findByVmIdAndUserId(vm.getId(), userId)
            .filter(
                row ->
                    row.getStatus() == ConsoleSessionStatus.ACTIVE
                        && row.getExpiresAt().isAfter(now))
            .isPresent();
    if (replacesActive) {
      active--;
    }
    if (active >= muxonConsoleProperties.getMaxSessionsPerUser()) {
      throw new IllegalStateException(
          "Maximum number of active console sessions reached; close an existing session and retry");
    }
    log.debug(
        "VM console API: pre-resolve tenantId={} vmId={} userId={} activeSessions={}/{}",
        tenantId,
        vmId,
        userId,
        active,
        muxonConsoleProperties.getMaxSessionsPerUser());

    String vmProviderId =
        grantProviderResolver
            .resolveProviderId(vm.getTenantDatacenterGrantId())
            .orElseThrow(() -> new IllegalStateException("No VM provider for this datacenter"));

    Map<String, Object> resolvePayload = new HashMap<>();
    resolvePayload.put(
        VmConsoleResolvePayloadKeys.TENANT_DATACENTER_GRANT_ID,
        vm.getTenantDatacenterGrantId().toString());
    resolvePayload.put(VmConsoleResolvePayloadKeys.PROVIDER_ID, vmProviderId);
    resolvePayload.put(
        VmConsoleResolvePayloadKeys.EXTERNAL_ID,
        vm.getExternalId() != null ? vm.getExternalId() : "");
    resolvePayload.put(
        VmConsoleResolvePayloadKeys.NODE_ID,
        vm.getNodeId() != null ? vm.getNodeId().toString() : "");

    CommandMessage consoleCommand =
        CommandMessage.builder()
            .queueType(VmQueueCommands.CONSOLE_RESOLVE)
            .entityType(EntityType.VM)
            .entityId(vm.getId())
            .payload(resolvePayload)
            .metadata(Map.of("source", "api", "requestId", generateRequestId()))
            .source("core-services")
            .actorType("USER")
            .actorUserId(userId)
            .actorService("api")
            .createdAt(Instant.now())
            .build();

    UUID commandId = commandQueue.sendCommand(consoleCommand);
    log.info(
        "VM console API: enqueued resolve commandId={} vmId={} tenantId={}",
        commandId,
        vmId,
        tenantId);
    Map<String, Object> resolved =
        waitForConsoleResolve(commandId, muxonConsoleProperties.getResolveTimeoutSeconds());
    log.info(
        "VM console API: orchestrator returned payload for commandId={} vmId={}", commandId, vmId);

    if (!isTruthy(resolved.get(VmConsoleResolvePayloadKeys.RESOLVED))) {
      log.warn(
          "VM console API: resolve payload missing truthy resolved flag commandId={} vmId={} keys={}",
          commandId,
          vmId,
          resolved != null ? resolved.keySet() : null);
      throw new IllegalStateException("Console resolution did not complete successfully");
    }

    Object typeObj = resolved.get(VmConsoleResolvePayloadKeys.CONSOLE_TYPE);
    if (typeObj == null) {
      throw new IllegalStateException("Orchestrator returned no console type");
    }
    VmConsoleType consoleType;
    try {
      consoleType = VmConsoleType.valueOf(typeObj.toString());
    } catch (IllegalArgumentException e) {
      throw new IllegalStateException("Unknown console type: " + typeObj);
    }

    Object hostObj = resolved.get(VmConsoleResolvePayloadKeys.HOST);
    Object portObj = resolved.get(VmConsoleResolvePayloadKeys.PORT);
    if (hostObj == null || portObj == null) {
      throw new IllegalStateException("Orchestrator returned incomplete console endpoint");
    }
    String host = hostObj.toString();
    int port = payloadPort(portObj);
    boolean tls = isTruthy(resolved.get(VmConsoleResolvePayloadKeys.TLS));

    Object pwObj = resolved.get(VmConsoleResolvePayloadKeys.PASSWORD);
    String hypervisorPassword =
        pwObj != null && !pwObj.toString().isEmpty() ? pwObj.toString() : null;

    log.info(
        "VM console API: resolved endpoint vmId={} commandId={} consoleType={} host={} port={} tls={} hasPassword={}",
        vmId,
        commandId,
        consoleType,
        host,
        port,
        tls,
        hypervisorPassword != null);

    String token = new BigInteger(130, new SecureRandom()).toString(32);
    int timeoutMinutes = resolveConsoleTimeoutMinutes(tenantId);
    Instant expiresAt = Instant.now().plus(timeoutMinutes, ChronoUnit.MINUTES);

    TransactionTemplate tx = new TransactionTemplate(transactionManager);
    tx.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW);
    tx.executeWithoutResult(
        status -> {
          ConsoleSessionEntity session =
              consoleSessionRepository
                  .findByVmIdAndUserId(vm.getId(), userId)
                  .orElseGet(
                      () -> {
                        ConsoleSessionEntity created = new ConsoleSessionEntity();
                        created.setVmId(vm.getId());
                        created.setTenantId(tenantId);
                        created.setUserId(userId);
                        return created;
                      });
          if (!tenantId.equals(session.getTenantId())) {
            throw new AccessDeniedException("VM tenant mismatch");
          }
          session.setToken(token);
          session.setProviderId(UUID.fromString(vmProviderId));
          session.setConsoleType(mapPersistenceConsoleType(consoleType));
          session.setHypervisorHost(host);
          session.setHypervisorPort(port);
          session.setHypervisorPassword(hypervisorPassword);
          session.setTls(tls);
          putIfPresentString(
              resolved,
              VmConsoleResolvePayloadKeys.UPSTREAM_WEB_SOCKET_URL,
              session::setUpstreamWsUrl);
          putIfPresentString(
              resolved,
              VmConsoleResolvePayloadKeys.UPSTREAM_WEB_SOCKET_COOKIE,
              session::setUpstreamWsCookie);
          putIfPresentString(
              resolved,
              VmConsoleResolvePayloadKeys.UPSTREAM_WEB_SOCKET_CSRF,
              session::setUpstreamWsCsrf);
          putIfPresentString(
              resolved,
              VmConsoleResolvePayloadKeys.UPSTREAM_WEB_SOCKET_AUTHORIZATION,
              session::setUpstreamWsAuthorization);
          session.setStatus(ConsoleSessionStatus.ACTIVE);
          session.setExpiresAt(expiresAt);
          session.setClosedAt(null);
          if (session.getCreatedAt() == null) {
            session.setCreatedAt(Instant.now());
          }
          session.setLastActivityAt(Instant.now());
          consoleSessionRepository.save(session);
        });

    VmConsoleResponse response = new VmConsoleResponse();
    response.setUrl(URI.create(buildConsoleProxyWsUrl(token)));
    response.setToken(token);
    response.setExpiresAt(expiresAt.atOffset(ZoneOffset.UTC));
    response.setConsoleType(mapApiConsoleType(consoleType));
    response.setRemotePassword(hypervisorPassword);
    log.info(
        "VM console API: session ready vmId={} tenantId={} userId={} sessionRowSaved consoleType={} "
            + "hypervisorTarget={}:{} tls={} tokenLength={} expiresAt={}",
        vmId,
        tenantId,
        userId,
        consoleType,
        host,
        port,
        tls,
        token.length(),
        expiresAt);
    return response;
  }

  private static int payloadPort(Object portObj) {
    if (portObj instanceof Number n) {
      return n.intValue();
    }
    return Integer.parseInt(portObj.toString());
  }

  /** JSONB / Jackson may represent booleans as Boolean, or other truthy forms after round-trips. */
  private static boolean isTruthy(Object v) {
    if (v == null) {
      return false;
    }
    if (Boolean.TRUE.equals(v)) {
      return true;
    }
    if (v instanceof Boolean b) {
      return b;
    }
    if (v instanceof Number n) {
      return n.intValue() != 0;
    }
    String s = v.toString().trim();
    return "true".equalsIgnoreCase(s) || "1".equals(s);
  }

  private Map<String, Object> waitForConsoleResolve(UUID commandId, int timeoutSeconds) {
    Instant deadline = Instant.now().plusSeconds(timeoutSeconds);
    int pollCount = 0;
    while (Instant.now().isBefore(deadline)) {
      pollCount++;

      // REQUIRES_NEW + clear() forces fresh DB read bypassing all Hibernate caches
      Optional<QueueEntryEntity> opt =
          queueEntryPollReadTemplate.execute(
              status -> {
                entityManager.clear();
                return queueEntryRepository.findById(commandId);
              });

      if (opt.isEmpty()) {
        throw new IllegalStateException("Console resolve command disappeared");
      }
      QueueEntryEntity row = opt.get();
      QueueStatus rowStatus = row.getStatus();

      if (pollCount == 1
          || pollCount % 25 == 0
          || rowStatus == QueueStatus.COMPLETED
          || rowStatus == QueueStatus.FAILED) {
        log.info(
            "VM console API: poll #{} commandId={} status={} hasPayload={} payloadKeys={}",
            pollCount,
            commandId,
            rowStatus,
            row.getPayload() != null,
            row.getPayload() != null ? row.getPayload().keySet() : null);
      }

      if (rowStatus == QueueStatus.COMPLETED) {
        Map<String, Object> p = row.getPayload();
        if (p == null) {
          throw new IllegalStateException("Console resolve completed without payload");
        }
        log.info("VM console API: poll loop exiting after {} iterations with COMPLETED", pollCount);
        return p;
      }
      if (rowStatus == QueueStatus.FAILED) {
        String msg = row.getErrorMessage();
        log.warn(
            "VM console API: poll loop exiting after {} iterations with FAILED: {}",
            pollCount,
            msg);
        throw new IllegalStateException(
            msg != null && !msg.isBlank()
                ? operationErrorText.forCaller(msg)
                : "Console resolution failed");
      }
      try {
        Thread.sleep(200);
      } catch (InterruptedException e) {
        Thread.currentThread().interrupt();
        throw new IllegalStateException("Interrupted while waiting for console resolution", e);
      }
    }
    log.error(
        "VM console API: poll loop timeout after {} iterations ({} sec) commandId={} - orchestrator may not be running or on different DB",
        pollCount,
        timeoutSeconds,
        commandId);
    throw new IllegalStateException(
        "Console resolution timed out after "
            + timeoutSeconds
            + "s; ensure the orchestrator is running");
  }

  public VmOperationResponse attachVmIso(UUID tenantId, UUID vmId, VmIsoAttachRequest request) {
    requireContentLibraryRead(tenantId);
    VmEntity vm = requireVmForTenant(tenantId, vmId);
    requireNoTransfer(vm);
    actions.check(vm, VmAction.ISO);
    if (vm.getStatus() != com.yorel.muxon.api.enums.VmStatus.ACTIVE) {
      throw new IllegalStateException("VM must be active to attach an ISO");
    }
    UUID isoId = request.getContentItemId();
    ContentItemEntity iso =
        contentItemRepository
            .findById(isoId)
            .orElseThrow(() -> new EntityNotFoundException("Content item not found: " + isoId));
    assertContentItemReadableByTenant(tenantId, iso);
    if (!"iso".equalsIgnoreCase(iso.getContentType())) {
      throw new IllegalArgumentException("content_item_id must reference an iso item");
    }
    if (!"available".equalsIgnoreCase(iso.getContentStatus())) {
      throw new IllegalArgumentException("ISO content item must be available in the content store");
    }
    log.debug(
        "VM attachIso gRPC: vmId={}, isoContentItemId={}, grantId={}, externalIdSet={}",
        vmId,
        isoId,
        vm.getTenantDatacenterGrantId(),
        vm.getExternalId() != null && !vm.getExternalId().isBlank());
    JobResponse job =
        vmWorkflowStub.attachIso(
            AttachIsoVMRequest.newBuilder()
                .setVmId(vm.getId().toString())
                .setExternalId(vm.getExternalId() != null ? vm.getExternalId() : "")
                .setGrantId(vm.getTenantDatacenterGrantId().toString())
                .setIsoContentId(isoId.toString())
                .build());
    return buildOperationResponse(job, "ISO attach initiated — job: ");
  }

  public VmOperationResponse detachVmIso(UUID tenantId, UUID vmId, VmIsoDetachRequest request) {
    VmEntity vm = requireVmForTenant(tenantId, vmId);
    requireNoTransfer(vm);
    actions.check(vm, VmAction.ISO);
    String deviceName = request.getDeviceName();
    InstallSpec install = readInstall(vm);
    if (InstallSpec.DEVICE_NAME.equals(deviceName)
        && (install == null || install.isoItemId() == null)) {
      throw new IllegalArgumentException("This VM has no install ISO attached");
    }
    log.debug(
        "VM detachIso gRPC: vmId={}, deviceName={}, grantId={}, externalIdSet={}",
        vmId,
        deviceName,
        vm.getTenantDatacenterGrantId(),
        vm.getExternalId() != null && !vm.getExternalId().isBlank());
    JobResponse detachJob =
        vmWorkflowStub.detachIso(
            DetachIsoVMRequest.newBuilder()
                .setVmId(vm.getId().toString())
                .setExternalId(vm.getExternalId() != null ? vm.getExternalId() : "")
                .setGrantId(vm.getTenantDatacenterGrantId().toString())
                .setDeviceName(deviceName)
                .build());
    return buildOperationResponse(detachJob, "ISO detach initiated — job: ");
  }

  public VmPublishTemplateResponse publishVmAsTemplate(
      UUID tenantId, UUID vmId, VmPublishTemplateRequest request) {
    requirePermissionForTenant(tenantId, Permission.VM_READ);
    requirePermissionForTenant(tenantId, Permission.CONTENT_LIBRARY_PUBLISH_TEMPLATE);
    VmEntity vm = requireVmForTenant(tenantId, vmId);
    requireNoTransfer(vm);
    actions.check(vm, VmAction.PUBLISH_TEMPLATE);
    com.yorel.muxon.api.enums.VmStatus st = vm.getStatus();
    if (st != com.yorel.muxon.api.enums.VmStatus.ACTIVE
        && st != com.yorel.muxon.api.enums.VmStatus.STOPPED) {
      throw new IllegalStateException("VM must be active or stopped to publish as template");
    }
    contentLibraryService.requireWriteAccess(tenantId, request.getLibraryId());

    ContentItemEntity item = new ContentItemEntity();
    item.setLibraryId(request.getLibraryId());
    item.setName(request.getTemplateName());
    item.setDescription(request.getDescription());
    item.setContentType("vm_template");
    if (request.getVersionLabel() != null) {
      item.setVersionLabel(request.getVersionLabel());
    }
    item.setMetadata(request.getMetadata());
    item.setContentStatus("pending");
    ContentItemEntity saved = contentItemRepository.save(item);
    contentLibraryProviderPathBuilder.applyProviderPaths(saved);
    saved = contentItemRepository.save(saved);

    PublishVMTemplateRequest pubGrpc =
        PublishVMTemplateRequest.newBuilder()
            .setVmId(vm.getId().toString())
            .setExternalId(vm.getExternalId() != null ? vm.getExternalId() : "")
            .setGrantId(vm.getTenantDatacenterGrantId().toString())
            .setContentItemId(saved.getId().toString())
            .build();
    log.debug(
        "VM publish template gRPC: vmId={}, contentItemId={}, libraryId={}, grantId={}",
        vmId,
        saved.getId(),
        request.getLibraryId(),
        vm.getTenantDatacenterGrantId());
    JobResponse publishJob = vmWorkflowStub.publishVMTemplate(pubGrpc);

    VmPublishTemplateResponse response = new VmPublishTemplateResponse();
    response.setContentItemId(saved.getId());
    response.setOperationId(UUID.fromString(publishJob.getJobId()));
    response.setMessage("Template publishing initiated — job: " + publishJob.getJobId());
    return response;
  }

  /** The hypervisor refuses to change a VM while it copies its disks or moves it. */
  private void requireNoTransfer(VmEntity vm) {
    requireNoBackup(vm);
    if (moveJobs.isMoving(vm.getId())) {
      throw beingMoved();
    }
  }

  private static IllegalStateException beingMoved() {
    return new IllegalStateException(
        "The VM is being moved to another server. Try again when that is done.");
  }

  private void requireNoBackup(VmEntity vm) {
    boolean busy =
        jobRepository
            .findByTargetEntityIdInAndStatusInOrderByCreatedAtAsc(
                List.of(vm.getId()), Set.of(JobStatus.PENDING, JobStatus.RUNNING))
            .stream()
            .anyMatch(
                job ->
                    job.getJobType() == JobType.VM_BACKUP
                        || job.getJobType() == JobType.VM_RESTORE);
    if (busy) {
      throw new IllegalStateException(
          "The VM is being backed up or restored. Try again when that is done.");
    }
  }

  private VmEntity requireVmForTenant(UUID tenantId, UUID vmId) {
    return vmRepository
        .findByIdAndTenantId(vmId, tenantId)
        .orElseThrow(() -> new EntityNotFoundException("VM not found"));
  }

  private static Sort vmListSort(String sortField, String order) {
    String f = sortField != null ? sortField : "created_at";
    String property =
        switch (f) {
          case "name" -> "name";
          case "updated_at" -> "updatedAt";
          case "status" -> "status";
          default -> "createdAt";
        };
    Sort.Direction direction =
        "asc".equalsIgnoreCase(order) ? Sort.Direction.ASC : Sort.Direction.DESC;
    return Sort.by(direction, property);
  }

  private Vm mapEntityToApi(VmEntity entity, boolean showsInfrastructure) {
    Vm vm = new Vm();
    vm.setId(entity.getId());
    vm.setName(entity.getName());
    vm.setDescription(entity.getDescription());
    vm.setStatus(VmStatus.valueOf(entity.getStatus().name()));
    vm.setPowerState(VmPowerState.valueOf(entity.getPowerState().name()));
    vm.setTenantDatacenterGrantId(entity.getTenantDatacenterGrantId());
    vm.setStackId(entity.getStackId());
    vm.setSpec(readSpec(entity));
    vm.setMoveWhileRunning(
        entity.isMoveWhileRunning()
            && (entity.getSpec() == null
                || !VmSpecs.hasDevices(objectMapper.readTree(entity.getSpec()))));
    if (showsInfrastructure) {
      vm.setProviderId(entity.getProviderId());
      vm.setNodeId(entity.getNodeId());
      if (entity.getNodeId() != null && nodeRepository != null) {
        nodeRepository.findById(entity.getNodeId()).ifPresent(n -> vm.setNodeName(n.getName()));
      }
      vm.setExternalId(entity.getExternalId());
    }
    vm.setContentItemId(entity.getContentItemId());
    if (entity.getAttachedIsoItemIds() != null && !entity.getAttachedIsoItemIds().isEmpty()) {
      vm.setAttachedIsoItemIds(new ArrayList<>(entity.getAttachedIsoItemIds()));
    }
    InstallSpec install = readInstall(entity);
    if (install != null) {
      vm.setInstallIsoContentItemId(install.isoItemId());
      if (install.answerFile() != null) {
        vm.setAnswerFileFormat(install.answerFile().format().name().toLowerCase(Locale.ROOT));
      }
    }
    vm.setIpAddresses(entity.getIpAddresses());
    vm.setHostname(entity.getHostname());
    // Note: resourceUsage is stored as JSON string in entity, would need proper deserialization
    vm.setResourceUsage(null);
    vm.setMetadata(entity.getMetadata());
    vm.setTags(entity.getTags());
    vm.setCreatedAt(entity.getCreatedAt().atOffset(ZoneOffset.UTC));
    vm.setUpdatedAt(entity.getUpdatedAt().atOffset(ZoneOffset.UTC));
    vm.setStartedAt(
        entity.getStartedAt() != null ? entity.getStartedAt().atOffset(ZoneOffset.UTC) : null);
    vm.setStoppedAt(
        entity.getStoppedAt() != null ? entity.getStoppedAt().atOffset(ZoneOffset.UTC) : null);

    // Customization status — map the stored JSON to the API model; omit seedPath (internal).
    if (entity.getCustomizationStatus() != null && !entity.getCustomizationStatus().isBlank()) {
      try {
        var apiStatus = new com.yorel.muxon.api.model.CustomizationStatus();
        var internalStatus =
            objectMapper.readValue(
                entity.getCustomizationStatus(),
                com.yorel.muxon.customization.model.CustomizationStatus.class);
        if (internalStatus.getPhase() != null) {
          apiStatus.setPhase(
              com.yorel.muxon.api.model.CustomizationPhase.valueOf(
                  internalStatus.getPhase().name()));
        }
        apiStatus.setSubPhase(internalStatus.getSubPhase());
        apiStatus.setMessage(internalStatus.getMessage());
        if (internalStatus.getStartedAt() != null) {
          apiStatus.setStartedAt(internalStatus.getStartedAt().atOffset(java.time.ZoneOffset.UTC));
        }
        if (internalStatus.getCompletedAt() != null) {
          apiStatus.setCompletedAt(
              internalStatus.getCompletedAt().atOffset(java.time.ZoneOffset.UTC));
        }
        vm.setCustomizationStatus(apiStatus);
      } catch (Exception e) {
        log.warn(
            "Failed to parse customization status for VM {}: {}", entity.getId(), e.getMessage());
      }
    }

    return vm;
  }

  private String vmSpecToJson(VmSpec spec) {
    if (spec == null) {
      return "{}";
    }
    try {
      return objectMapper.writeValueAsString(spec);
    } catch (Exception e) {
      throw new RuntimeException("Failed to serialize VM spec to JSON", e);
    }
  }

  private VmOperationResponse buildOperationResponse(JobResponse job, String message) {
    VmOperationResponse response = new VmOperationResponse();
    response.setMessage(message + job.getJobId());
    response.setOperationId(UUID.fromString(job.getJobId()));
    return response;
  }

  private CommandMessage buildCreateCommand(VmEntity vm, VmCreateRequest request) {
    Map<String, Object> payload = new HashMap<>();
    payload.put("spec", vm.getSpec() != null ? vm.getSpec() : "{}");
    payload.put("tenantDatacenterGrantId", request.getTenantDatacenterGrantId().toString());
    payload.put("name", request.getName());
    if (request.getMetadata() != null) {
      payload.put("metadata", request.getMetadata());
    }
    if (request.getTags() != null) {
      payload.put("tags", request.getTags());
    }
    if (request.getContentItemId() != null) {
      payload.put("contentItemId", request.getContentItemId().toString());
    }
    if (request.getIsoContentItemIds() != null && !request.getIsoContentItemIds().isEmpty()) {
      payload.put(
          "isoContentItemIds",
          request.getIsoContentItemIds().stream().map(UUID::toString).toList());
    }
    return CommandMessage.builder()
        .queueType("VM_CREATE_COMMAND")
        .entityType(EntityType.VM)
        .entityId(vm.getId())
        .payload(payload)
        .metadata(Map.of("source", "api", "requestId", generateRequestId()))
        .source("core-services")
        .actorType("USER")
        .actorUserId(getCurrentUserId())
        .actorService("api")
        .createdAt(Instant.now())
        .build();
  }

  private CreateVMRequest buildGrpcCreateRequest(VmEntity vm, VmCreateRequest request) {
    CreateVMRequest.Builder b =
        CreateVMRequest.newBuilder()
            .setVmId(vm.getId().toString())
            .setTenantDatacenterGrantId(request.getTenantDatacenterGrantId().toString())
            .setSpecJson(vm.getSpec() != null ? vm.getSpec() : "{}")
            .setCorrelationId(generateRequestId());
    if (request.getIsoContentItemIds() != null) {
      request.getIsoContentItemIds().forEach(id -> b.addIsoContentIds(id.toString()));
    }
    return b.build();
  }

  /**
   * Merge a vm_template content item into the VM spec.
   *
   * <p>- templateSpec.compute -> vmSpec.compute - templateSpec.disks -> vmSpec.storage.disks (by
   * index) - request spec can override by increasing resources (never decrease below template
   * minimums)
   */
  private void requireAvailableIso(UUID tenantId, UUID isoId, String field) {
    ContentItemEntity iso =
        contentItemRepository
            .findById(isoId)
            .orElseThrow(() -> new EntityNotFoundException("Content item not found: " + isoId));
    assertContentItemReadableByTenant(tenantId, iso);
    if (!"iso".equalsIgnoreCase(iso.getContentType())) {
      throw new IllegalArgumentException(field + " must reference an iso item");
    }
    if (!"available".equalsIgnoreCase(iso.getContentStatus())) {
      throw new IllegalArgumentException(
          "ISO content item must be available in the content store before VM create");
    }
  }

  private String pendingCustomizationStatus() {
    var status = new com.yorel.muxon.customization.model.CustomizationStatus();
    status.setPhase(com.yorel.muxon.customization.model.CustomizationPhase.PENDING);
    status.setStartedAt(Instant.now());
    return objectMapper.writeValueAsString(status);
  }

  /** The stored size, disks and network cards, or null if they cannot be read. */
  private VmSpec readSpec(VmEntity vm) {
    if (vm.getSpec() == null) {
      return null;
    }
    try {
      return objectMapper.readValue(vm.getSpec(), VmSpec.class);
    } catch (JacksonException e) {
      log.warn("Failed to parse the spec of VM {}: {}", vm.getId(), e.getMessage());
      return null;
    }
  }

  private InstallSpec readInstall(VmEntity vm) {
    return vm.getInstall() == null
        ? null
        : objectMapper.readValue(vm.getInstall(), InstallSpec.class);
  }

  /** The quota check and the provider both rely on a VM's size being known. */
  private static void requireComputeSize(VmSpec spec) {
    ComputeSpec compute = spec != null ? spec.getCompute() : null;
    if (compute == null || compute.getCpus() == null || compute.getMemorySizeMb() == null) {
      throw new IllegalArgumentException(
          "spec.compute.cpus and spec.compute.memorySizeMb are required unless a compute profile"
              + " or a template provides them");
    }
  }

  private static void requireDiskCount(VmSpec spec) {
    if (spec.getStorage() != null
        && spec.getStorage().getDisks() != null
        && spec.getStorage().getDisks().size() > VmDiskSize.MAX_DISKS) {
      throw new IllegalArgumentException(
          "spec.storage.disks can list at most " + VmDiskSize.MAX_DISKS + " disks");
    }
  }

  private VmSpec mergeTemplateIntoVmSpec(ContentItemEntity templateItem, VmSpec requestSpec) {
    if (templateItem.getTemplateSpec() == null) {
      throw new IllegalStateException("Template content item is missing template_spec in database");
    }
    VmTemplateSpec tpl =
        objectMapper.convertValue(templateItem.getTemplateSpec(), VmTemplateSpec.class);
    if (tpl.getSpec() == null || tpl.getSpec().getCompute() == null) {
      throw new IllegalStateException("templateSpec.spec.compute is required");
    }
    List<VmTemplateDiskSpec> tplDisks = tpl.getSpec().getDisks();
    if (tplDisks == null || tplDisks.isEmpty()) {
      throw new IllegalStateException("templateSpec.spec.disks must have at least 1 disk");
    }

    VmSpec out = new VmSpec();

    // Compute
    ComputeSpec compute = new ComputeSpec();
    int tplCpus = tpl.getSpec().getCompute().getCpuCores();
    int tplMem = tpl.getSpec().getCompute().getMemoryMB();

    Integer reqCpusObj =
        requestSpec != null && requestSpec.getCompute() != null
            ? requestSpec.getCompute().getCpus()
            : null;
    Integer reqMemObj =
        requestSpec != null && requestSpec.getCompute() != null
            ? requestSpec.getCompute().getMemorySizeMb()
            : null;
    int reqCpus = reqCpusObj != null ? reqCpusObj : tplCpus;
    int reqMem = reqMemObj != null ? reqMemObj : tplMem;

    if (reqCpus < tplCpus) {
      throw new IllegalArgumentException(
          "spec.compute.cpus cannot be less than template cpuCores (" + tplCpus + ")");
    }
    if (reqMem < tplMem) {
      throw new IllegalArgumentException(
          "spec.compute.memorySizeMb cannot be less than template memoryMB (" + tplMem + ")");
    }
    compute.setCpus(reqCpus);
    compute.setMemorySizeMb(reqMem);
    if (requestSpec != null && requestSpec.getCompute() != null) {
      compute.setNestedVirtualization(requestSpec.getCompute().getNestedVirtualization());
      compute.setCpuType(requestSpec.getCompute().getCpuType());
      compute.setGuaranteedCpus(requestSpec.getCompute().getGuaranteedCpus());
      compute.setGuaranteedMemoryMb(requestSpec.getCompute().getGuaranteedMemoryMb());
    }
    out.setCompute(compute);

    // Storage disks
    StorageSpec storage = new StorageSpec();
    List<DiskSpec> reqDisks =
        requestSpec != null && requestSpec.getStorage() != null
            ? requestSpec.getStorage().getDisks()
            : null;
    java.util.ArrayList<DiskSpec> disks = new java.util.ArrayList<>();
    for (int i = 0; i < tplDisks.size(); i++) {
      VmTemplateDiskSpec td = tplDisks.get(i);
      long tplSizeMb = (td.getSizeBytes() + (1024L * 1024L - 1)) / (1024L * 1024L);
      Integer reqSizeMbObj =
          (reqDisks != null && i < reqDisks.size() && reqDisks.get(i) != null)
              ? reqDisks.get(i).getSizeMb()
              : null;
      long reqSizeMb = reqSizeMbObj != null ? reqSizeMbObj.longValue() : tplSizeMb;
      if (reqSizeMb < tplSizeMb) {
        throw new IllegalArgumentException(
            "spec.storage.disks[" + i + "].sizeMb cannot be less than template disk size");
      }
      DiskSpec d = new DiskSpec();
      d.setSizeMb((int) reqSizeMb);
      if (reqDisks != null && i < reqDisks.size() && reqDisks.get(i) != null) {
        d.setStorageClass(reqDisks.get(i).getStorageClass());
      }
      disks.add(d);
    }
    // Disks beyond the template's are new, empty ones.
    if (reqDisks != null && reqDisks.size() > tplDisks.size()) {
      disks.addAll(reqDisks.subList(tplDisks.size(), reqDisks.size()));
    }
    storage.setDisks(disks);
    if (requestSpec != null && requestSpec.getStorage() != null) {
      storage.setVmStorageClass(requestSpec.getStorage().getVmStorageClass());
    }
    out.setStorage(storage);

    // Pass-through (network/os) from request if present
    if (requestSpec != null) {
      out.setNetwork(requestSpec.getNetwork());
      out.setOs(requestSpec.getOs());
      out.setDevices(requestSpec.getDevices());
    }
    return out;
  }

  /**
   * Validates the customization spec against template constraints and platform rules. Throws {@link
   * IllegalArgumentException} on any violation.
   */
  private void validateCustomizationSpec(
      com.yorel.muxon.api.model.VmCustomizationSpec spec, ContentItemEntity templateItem) {

    // Derive osFamily from template if not provided
    String osFamily = spec.getOsFamily() != null ? spec.getOsFamily().getValue() : null;
    if ((osFamily == null || osFamily.isBlank())
        && templateItem != null
        && templateItem.getTemplateSpec() != null) {
      Object meta = templateItem.getTemplateSpec().get("metadata");
      if (meta instanceof java.util.Map<?, ?> m) {
        Object of = m.get("osFamily");
        if (of != null) {
          var parsed =
              VmCustomizationSpec.OsFamilyEnum.fromValue(of.toString().trim().toLowerCase());
          osFamily = parsed != null ? parsed.getValue() : of.toString();
        }
      }
    }

    // Hostname length constraints
    if (spec.getHostname() != null && !spec.getHostname().isBlank()) {
      int max = "windows".equalsIgnoreCase(osFamily) ? 15 : 63;
      if (spec.getHostname().length() > max) {
        throw new IllegalArgumentException(
            "customization.hostname exceeds max length "
                + max
                + " for "
                + osFamily
                + " (got "
                + spec.getHostname().length()
                + " chars)");
      }
    }

    // OS family / spec consistency
    if ("linux".equalsIgnoreCase(osFamily) && spec.getWindows() != null) {
      throw new IllegalArgumentException(
          "customization.windows fields are not allowed when osFamily=linux");
    }
    if ("windows".equalsIgnoreCase(osFamily) && spec.getLinux() != null) {
      throw new IllegalArgumentException(
          "customization.linux fields are not allowed when osFamily=windows");
    }

    // Static NICs must have ipAddress + prefix + gateway
    if (spec.getNics() != null) {
      for (int i = 0; i < spec.getNics().size(); i++) {
        var nic = spec.getNics().get(i);
        if ("static"
            .equalsIgnoreCase(
                nic.getIpAllocation() != null ? nic.getIpAllocation().getValue() : "dhcp")) {
          if (nic.getIpAddress() == null || nic.getIpAddress().isBlank()) {
            throw new IllegalArgumentException(
                "customization.nics[" + i + "].ipAddress is required for static allocation");
          }
          if (nic.getPrefix() == null) {
            throw new IllegalArgumentException(
                "customization.nics[" + i + "].prefix is required for static allocation");
          }
          if (nic.getGateway() == null || nic.getGateway().isBlank()) {
            throw new IllegalArgumentException(
                "customization.nics[" + i + "].gateway is required for static allocation");
          }
        }
      }
    }
  }

  private CommandMessage buildStartCommand(VmEntity vm) {
    return CommandMessage.builder()
        .queueType("VM_START_COMMAND")
        .entityType(EntityType.VM)
        .entityId(vm.getId())
        .payload(Map.of("vmId", vm.getId().toString()))
        .metadata(Map.of("source", "api", "requestId", generateRequestId()))
        .source("core-services")
        .actorType("USER")
        .actorUserId(getCurrentUserId())
        .actorService("api")
        .createdAt(Instant.now())
        .build();
  }

  private CommandMessage buildStopCommand(VmEntity vm) {
    return CommandMessage.builder()
        .queueType("VM_STOP_COMMAND")
        .entityType(EntityType.VM)
        .entityId(vm.getId())
        .payload(Map.of("vmId", vm.getId().toString()))
        .metadata(Map.of("source", "api", "requestId", generateRequestId()))
        .source("core-services")
        .actorType("USER")
        .actorUserId(getCurrentUserId())
        .actorService("api")
        .createdAt(Instant.now())
        .build();
  }

  private CommandMessage buildRestartCommand(VmEntity vm) {
    return CommandMessage.builder()
        .queueType("VM_RESTART_COMMAND")
        .entityType(EntityType.VM)
        .entityId(vm.getId())
        .payload(Map.of("vmId", vm.getId().toString()))
        .metadata(Map.of("source", "api", "requestId", generateRequestId()))
        .source("core-services")
        .actorType("USER")
        .actorUserId(getCurrentUserId())
        .actorService("api")
        .createdAt(Instant.now())
        .build();
  }

  private CommandMessage buildSuspendCommand(VmEntity vm) {
    return CommandMessage.builder()
        .queueType("VM_SUSPEND_COMMAND")
        .entityType(EntityType.VM)
        .entityId(vm.getId())
        .payload(Map.of("vmId", vm.getId().toString()))
        .metadata(Map.of("source", "api", "requestId", generateRequestId()))
        .source("core-services")
        .actorType("USER")
        .actorUserId(getCurrentUserId())
        .actorService("api")
        .createdAt(Instant.now())
        .build();
  }

  private CommandMessage buildResumeCommand(VmEntity vm) {
    return CommandMessage.builder()
        .queueType("VM_RESUME_COMMAND")
        .entityType(EntityType.VM)
        .entityId(vm.getId())
        .payload(Map.of("vmId", vm.getId().toString()))
        .metadata(Map.of("source", "api", "requestId", generateRequestId()))
        .source("core-services")
        .actorType("USER")
        .actorUserId(getCurrentUserId())
        .actorService("api")
        .createdAt(Instant.now())
        .build();
  }

  private CommandMessage buildDeleteCommand(VmEntity vm) {
    return CommandMessage.builder()
        .queueType("VM_DELETE_COMMAND")
        .entityType(EntityType.VM)
        .entityId(vm.getId())
        .payload(Map.of("vmId", vm.getId().toString()))
        .metadata(Map.of("source", "api", "requestId", generateRequestId()))
        .source("core-services")
        .actorType("USER")
        .actorUserId(getCurrentUserId())
        .actorService("api")
        .createdAt(Instant.now())
        .build();
  }

  private CommandMessage buildAttachIsoCommand(VmEntity vm, UUID contentItemId) {
    Map<String, Object> payload = new HashMap<>();
    payload.put("vmId", vm.getId().toString());
    payload.put("contentItemId", contentItemId.toString());
    return CommandMessage.builder()
        .queueType("VM_ATTACH_ISO_COMMAND")
        .entityType(EntityType.VM)
        .entityId(vm.getId())
        .payload(payload)
        .metadata(Map.of("source", "api", "requestId", generateRequestId()))
        .source("core-services")
        .actorType("USER")
        .actorUserId(getCurrentUserId())
        .actorService("api")
        .createdAt(Instant.now())
        .build();
  }

  private CommandMessage buildDetachIsoCommand(VmEntity vm, String deviceName) {
    Map<String, Object> payload = new HashMap<>();
    payload.put("vmId", vm.getId().toString());
    payload.put("deviceName", deviceName);
    return CommandMessage.builder()
        .queueType("VM_DETACH_ISO_COMMAND")
        .entityType(EntityType.VM)
        .entityId(vm.getId())
        .payload(payload)
        .metadata(Map.of("source", "api", "requestId", generateRequestId()))
        .source("core-services")
        .actorType("USER")
        .actorUserId(getCurrentUserId())
        .actorService("api")
        .createdAt(Instant.now())
        .build();
  }

  private CommandMessage buildPublishTemplateCommand(VmEntity vm, UUID contentItemId) {
    Map<String, Object> payload = new HashMap<>();
    payload.put("vmId", vm.getId().toString());
    payload.put("contentItemId", contentItemId.toString());
    return CommandMessage.builder()
        .queueType("VM_PUBLISH_TEMPLATE_COMMAND")
        .entityType(EntityType.VM)
        .entityId(vm.getId())
        .payload(payload)
        .metadata(Map.of("source", "api", "requestId", generateRequestId()))
        .source("core-services")
        .actorType("USER")
        .actorUserId(getCurrentUserId())
        .actorService("api")
        .createdAt(Instant.now())
        .build();
  }

  private void requireContentLibraryRead(UUID tenantId) {
    Authentication authentication = SecurityContextHolder.getContext().getAuthentication();
    if (authentication == null || !(authentication.getPrincipal() instanceof UserPrincipal user)) {
      return;
    }
    if (!authorizationService.isAllowedForTenant(
        user, Permission.CONTENT_LIBRARY_READ.getAction(), tenantId.toString())) {
      throw new AccessDeniedException("content_library:read required");
    }
  }

  private void requirePermissionForTenant(UUID tenantId, Permission permission) {
    Authentication authentication = SecurityContextHolder.getContext().getAuthentication();
    if (authentication == null || !(authentication.getPrincipal() instanceof UserPrincipal user)) {
      return;
    }
    if (!authorizationService.isAllowedForTenant(
        user, permission.getAction(), tenantId.toString())) {
      throw new AccessDeniedException(permission.getAction() + " required");
    }
  }

  private void assertContentItemReadableByTenant(UUID tenantId, ContentItemEntity item) {
    ContentLibraryEntity lib =
        contentLibraryRepository
            .findById(item.getLibraryId())
            .orElseThrow(
                () ->
                    new EntityNotFoundException(
                        "Content library not found: " + item.getLibraryId()));
    boolean visible =
        lib.getTenantId().equals(tenantId)
            || lib.getTenantId().equals(ContentLibraryService.SYSTEM_TENANT_ID);
    if (!visible) {
      throw new EntityNotFoundException("Content item not found: " + item.getId());
    }
  }

  private UUID getCurrentUserId() {
    Authentication authentication = SecurityContextHolder.getContext().getAuthentication();
    if (authentication != null && authentication.getPrincipal() instanceof UserPrincipal user) {
      String subject = user.id();
      List<UserRoleBindingViewEntity> bindings =
          userRoleBindingViewRepository.findByExternalId(subject);
      if (!bindings.isEmpty() && bindings.get(0).getUserId() != null) {
        return bindings.get(0).getUserId();
      }

      // Backward-compatible fallback for environments where principal id is already idp_user.id.
      try {
        UUID candidateUserId = UUID.fromString(subject);
        if (idpUserRepository.existsById(candidateUserId)) {
          return candidateUserId;
        }
      } catch (IllegalArgumentException ignored) {
        // If the principal id is not UUID, leave actorUserId as null.
      }
    }
    return null;
  }

  private static void putIfPresentString(
      Map<String, Object> resolved, String key, Consumer<String> setter) {
    Object v = resolved.get(key);
    if (v == null) {
      return;
    }
    String s = v.toString();
    if (!s.isBlank()) {
      setter.accept(s);
    }
  }

  private String generateRequestId() {
    return "req-" + UUID.randomUUID().toString().substring(0, 8);
  }

  private String buildConsoleProxyWsUrl(String token) {
    String base = muxonConsoleProperties.getProxyWsBaseUrl();
    String enc = URLEncoder.encode(token, StandardCharsets.UTF_8);
    if (base.contains("?")) {
      return base + "&token=" + enc;
    }
    return base + "?token=" + enc;
  }

  private int resolveConsoleTimeoutMinutes(UUID tenantId) {
    int fallback = 15;
    Optional<SystemSettingsEntity> tenantSettings =
        systemSettingsRepository.findByTenantId(tenantId);
    if (tenantSettings.isPresent()) {
      Integer m = tenantSettings.get().getConsoleSessionTimeoutMinutes();
      if (m != null && m > 0) {
        return m;
      }
    }
    Optional<SystemSettingsEntity> systemSettings =
        systemSettingsRepository.findByTenantId(UUID.fromString(Constants.SYSTEM_ID));
    return systemSettings
        .map(SystemSettingsEntity::getConsoleSessionTimeoutMinutes)
        .filter(m -> m != null && m > 0)
        .orElse(fallback);
  }

  private static ConsoleSessionConsoleType mapPersistenceConsoleType(VmConsoleType type) {
    return switch (type) {
      case VNC -> ConsoleSessionConsoleType.VNC;
      case SPICE -> ConsoleSessionConsoleType.SPICE;
      case SERIAL -> ConsoleSessionConsoleType.SERIAL;
    };
  }

  private static com.yorel.muxon.api.model.VmConsoleResponse.ConsoleTypeEnum mapApiConsoleType(
      VmConsoleType type) {
    return switch (type) {
      case VNC -> com.yorel.muxon.api.model.VmConsoleResponse.ConsoleTypeEnum.VNC;
      case SPICE -> com.yorel.muxon.api.model.VmConsoleResponse.ConsoleTypeEnum.SPICE;
      case SERIAL -> com.yorel.muxon.api.model.VmConsoleResponse.ConsoleTypeEnum.SERIAL;
    };
  }
}
