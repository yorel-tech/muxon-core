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
package com.yorel.muxon.services.blueprint;

import com.yorel.muxon.api.model.BlueprintDeployRequest;
import com.yorel.muxon.api.model.BlueprintDeployment;
import com.yorel.muxon.api.model.BlueprintVm;
import com.yorel.muxon.api.model.ComputeSpec;
import com.yorel.muxon.api.model.DeviceRequest;
import com.yorel.muxon.api.model.DiskSpec;
import com.yorel.muxon.api.model.NetworkSpec;
import com.yorel.muxon.api.model.NicSpec;
import com.yorel.muxon.api.model.StorageSpec;
import com.yorel.muxon.api.model.VmCreateRequest;
import com.yorel.muxon.api.model.VmCreateResponse;
import com.yorel.muxon.api.model.VmSpec;
import com.yorel.muxon.auth.AuthorizationService;
import com.yorel.muxon.auth.Permission;
import com.yorel.muxon.auth.UserPrincipal;
import com.yorel.muxon.common.EntityNotFoundException;
import com.yorel.muxon.db.model.BlueprintEntity;
import com.yorel.muxon.db.model.StackEntity;
import com.yorel.muxon.db.model.SubnetEntity;
import com.yorel.muxon.db.model.TenantDatacenterGrantEntity;
import com.yorel.muxon.db.repository.TenantDatacenterGrantRepository;
import com.yorel.muxon.services.StackService;
import com.yorel.muxon.services.VmsService;
import com.yorel.muxon.services.VmsService.NewVm;
import com.yorel.muxon.services.approval.Approvals;
import com.yorel.muxon.services.approval.GovernedChange;
import com.yorel.muxon.services.blueprint.BlueprintDefinition.PlacementGroup;
import com.yorel.muxon.services.blueprint.BlueprintRenderer.RenderedVm;
import com.yorel.muxon.services.blueprint.BlueprintVmProperties.Disk;
import com.yorel.muxon.services.blueprint.BlueprintVmProperties.Network;
import com.yorel.muxon.services.placement.VmPlacement;
import com.yorel.muxon.web.exceptions.PermissionDeniedException;
import jakarta.validation.ConstraintViolation;
import jakarta.validation.Validator;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.security.core.Authentication;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

/** Deploys a blueprint as a new stack. */
@Service
public class BlueprintDeployService {

  private static final Logger log = LoggerFactory.getLogger(BlueprintDeployService.class);
  private static final int MB_PER_GB = 1024;
  private static final int MAX_DISK_GB = Integer.MAX_VALUE / MB_PER_GB;

  private final BlueprintService blueprintService;
  private final BlueprintReferences references;
  private final TenantDatacenterGrantRepository grantRepository;
  private final StackService stackService;
  private final VmsService vmsService;
  private final AuthorizationService authorizationService;
  private final Validator validator;
  private final ObjectMapper objectMapper;
  private final TransactionTemplate transaction;

  public BlueprintDeployService(
      BlueprintService blueprintService,
      BlueprintReferences references,
      TenantDatacenterGrantRepository grantRepository,
      StackService stackService,
      VmsService vmsService,
      AuthorizationService authorizationService,
      Validator validator,
      ObjectMapper objectMapper,
      PlatformTransactionManager transactionManager) {
    this.blueprintService = blueprintService;
    this.references = references;
    this.grantRepository = grantRepository;
    this.stackService = stackService;
    this.vmsService = vmsService;
    this.authorizationService = authorizationService;
    this.validator = validator;
    this.objectMapper = objectMapper;
    this.transaction = new TransactionTemplate(transactionManager);
  }

  private VmPlacement placement = VmPlacement.NONE;

  @Autowired
  void setPlacement(VmPlacement placement) {
    this.placement = placement;
  }

  private Approvals approvals = Approvals.NONE;

  @Autowired
  void setApprovals(Approvals approvals) {
    this.approvals = approvals;
  }

  private record Saved(UUID stackId, UUID datacenterId, List<NewVm> vms) {}

  /**
   * Saves the stack with all its VMs, or nothing, and then starts creating the VMs. A VM whose
   * creation cannot be started is reported with status ERROR, and the others go on.
   */
  public BlueprintDeployment deploy(
      UUID tenantId, UUID blueprintId, BlueprintDeployRequest request) {
    requirePermissions(tenantId);
    BlueprintEntity blueprint = blueprintService.require(tenantId, blueprintId);
    return deploy(
        tenantId,
        blueprint.getId(),
        new BlueprintSource(
            blueprint.getId(), blueprint.getDefinition(), Map.of(), request, (stack, vms) -> {}),
        request);
  }

  /** Deploys a blueprint that is not one of the tenant's own, with the same checks. */
  public BlueprintDeployment deploy(
      UUID tenantId, BlueprintSource source, BlueprintDeployRequest request) {
    requirePermissions(tenantId);
    return deploy(tenantId, null, source, request);
  }

  private BlueprintDeployment deploy(
      UUID tenantId, UUID blueprintId, BlueprintSource source, BlueprintDeployRequest request) {
    BlueprintDefinition definition = BlueprintParser.parse(source.definition());
    List<RenderedVm> rendered =
        render(
            definition,
            BlueprintInputs.resolve(definition.inputs(), toJson(request.getInputs())),
            request.getStackName());

    Saved saved =
        transaction.execute(
            status ->
                save(
                    tenantId,
                    blueprintId,
                    source,
                    request,
                    definition.placementGroups(),
                    rendered));

    List<BlueprintVm> vms = new ArrayList<>();
    for (int i = 0; i < rendered.size(); i++) {
      vms.add(dispatch(tenantId, rendered.get(i).resource(), saved.vms().get(i)));
    }
    return new BlueprintDeployment()
        .stackId(saved.stackId())
        .stackName(request.getStackName())
        .datacenterId(saved.datacenterId())
        .vms(vms);
  }

  /** The specs of the VMs in {@link #previewChanges}. */
  public List<VmSpec> preview(
      UUID tenantId, UUID blueprintId, UUID grantId, Map<String, Object> inputs) {
    return previewChanges(tenantId, blueprintId, grantId, inputs).stream()
        .map(GovernedChange.VmChange::after)
        .toList();
  }

  /**
   * The VMs that a deployment with these inputs would create, after the same checks but without
   * quota and names. Secret inputs may be left out, because they are used for passwords only.
   */
  public List<GovernedChange.VmChange> previewChanges(
      UUID tenantId, UUID blueprintId, UUID grantId, Map<String, Object> inputs) {
    return previewChanges(tenantId, blueprintId, grantId, null, inputs);
  }

  /**
   * @param stackName for the names of the VMs, or null when it is not known yet
   */
  public List<GovernedChange.VmChange> previewChanges(
      UUID tenantId, UUID blueprintId, UUID grantId, String stackName, Map<String, Object> inputs) {
    requirePermissions(tenantId);
    return previewChanges(
        tenantId,
        blueprintService.require(tenantId, blueprintId).getDefinition(),
        Map.of(),
        grantId,
        stackName,
        inputs);
  }

  /** The same for a blueprint that is not one of the tenant's own. */
  public List<GovernedChange.VmChange> previewChanges(
      UUID tenantId, BlueprintSource source, UUID grantId, Map<String, Object> inputs) {
    return previewChanges(tenantId, source, grantId, null, inputs);
  }

  /**
   * @param stackName for the names of the VMs, or null when it is not known yet
   */
  public List<GovernedChange.VmChange> previewChanges(
      UUID tenantId,
      BlueprintSource source,
      UUID grantId,
      String stackName,
      Map<String, Object> inputs) {
    requirePermissions(tenantId);
    return previewChanges(
        tenantId, source.definition(), source.templateIds(), grantId, stackName, inputs);
  }

  private List<GovernedChange.VmChange> previewChanges(
      UUID tenantId,
      String yaml,
      Map<String, UUID> templateIds,
      UUID grantId,
      String stackName,
      Map<String, Object> inputs) {
    BlueprintDefinition definition = BlueprintParser.parse(yaml);
    Map<String, JsonNode> values =
        BlueprintInputs.resolve(
            definition.inputs(), toJson(inputs), objectMapper.valueToTree("preview"));
    return vmsService.preview(
        tenantId,
        render(definition, values, stackName == null ? "preview" : stackName).stream()
            .map(vm -> toRequest(tenantId, grantId, null, templateIds, vm).customization(null))
            .toList());
  }

  private Map<String, JsonNode> toJson(Map<String, Object> inputs) {
    Map<String, JsonNode> json = new LinkedHashMap<>();
    if (inputs != null) {
      inputs.forEach((name, value) -> json.put(name, objectMapper.valueToTree(value)));
    }
    return json;
  }

  private static List<RenderedVm> render(
      BlueprintDefinition definition, Map<String, JsonNode> values, String stackName) {
    List<RenderedVm> rendered = BlueprintRenderer.render(definition, values, stackName);
    if (rendered.isEmpty()) {
      throw new IllegalArgumentException("With these inputs the blueprint creates no VM");
    }
    for (RenderedVm vm : rendered) {
      if (vm.properties().placementGroup() != null) {
        BlueprintParser.requireDeclaredGroup(
            vm.properties().placementGroup(),
            definition.placementGroups(),
            "resources." + vm.resource());
      }
    }
    return rendered;
  }

  private Saved save(
      UUID tenantId,
      UUID blueprintId,
      BlueprintSource source,
      BlueprintDeployRequest request,
      Map<String, PlacementGroup> groups,
      List<RenderedVm> rendered) {
    TenantDatacenterGrantEntity grant =
        grantRepository
            .findByIdAndTenant_Id(request.getTenantDatacenterGrantId(), tenantId)
            .orElseThrow(() -> new EntityNotFoundException("Tenant datacenter grant not found"));
    UUID datacenterId = grant.getDatacenter().getId();
    StackEntity stack =
        stackService.create(
            tenantId,
            datacenterId,
            request.getStackName(),
            request.getDescription(),
            null,
            request.getExpiresAt() == null ? null : request.getExpiresAt().toInstant());
    stack.setBlueprintId(blueprintId);
    Map<String, UUID> groupIds = new HashMap<>();
    groups.forEach(
        (name, group) ->
            groupIds.put(
                name,
                placement.createGroup(
                    tenantId,
                    grant.getId(),
                    stack.getId(),
                    request.getStackName() + "-" + name,
                    group.rule(),
                    group.required())));
    List<VmCreateRequest> vms =
        rendered.stream()
            .map(
                vm ->
                    toRequest(tenantId, grant.getId(), stack.getId(), source.templateIds(), vm)
                        .placementGroupId(groupIds.get(vm.properties().placementGroup())))
            .toList();
    List<NewVm> saved = vmsService.saveVms(tenantId, grant.getId(), vms);
    source.onSaved().saved(stack.getId(), saved.stream().map(vm -> vm.entity().getId()).toList());
    approvals.admit(
        new GovernedChange(
            GovernedChange.Kind.BLUEPRINT_DEPLOY,
            tenantId,
            grant.getId(),
            source.id(),
            request.getStackName(),
            saved.stream().map(NewVm::change).toList(),
            null,
            source.request(),
            request.getApprovalNote()));
    return new Saved(stack.getId(), datacenterId, saved);
  }

  private BlueprintVm dispatch(UUID tenantId, String resource, NewVm vm) {
    BlueprintVm result =
        new BlueprintVm().resource(resource).id(vm.entity().getId()).name(vm.entity().getName());
    try {
      VmCreateResponse response = vmsService.dispatchCreate(tenantId, vm);
      return result.status(BlueprintVm.StatusEnum.PENDING).jobId(response.getJob().getId());
    } catch (RuntimeException e) {
      log.error("Could not start creating VM {} of a blueprint", vm.entity().getId(), e);
      return result
          .status(BlueprintVm.StatusEnum.ERROR)
          .error("Creating the VM could not be started. Delete it and try again.");
    }
  }

  private VmCreateRequest toRequest(
      UUID tenantId, UUID grantId, UUID stackId, Map<String, UUID> templateIds, RenderedVm vm) {
    BlueprintVmProperties properties = vm.properties();
    String path = "resources." + vm.resource();
    if (properties.template() == null && properties.disks().isEmpty()) {
      throw new IllegalArgumentException(path + " needs a template or at least one disk");
    }

    List<DiskSpec> disks = new ArrayList<>();
    for (Disk disk : properties.disks()) {
      if (disk == null
          || disk.sizeGb() == null
          || disk.sizeGb() < 1
          || disk.sizeGb() > MAX_DISK_GB) {
        throw new IllegalArgumentException(path + ".disks: every disk needs a sizeGb of 1 or more");
      }
      disks.add(new DiskSpec().sizeMb(disk.sizeGb() * MB_PER_GB).storageClass(disk.storageClass()));
    }
    VmSpec spec =
        new VmSpec()
            .storage(new StorageSpec().disks(disks).vmStorageClass(properties.storageClass()))
            .os(properties.os());
    if (properties.cpus() != null
        || properties.memoryMb() != null
        || properties.cpuType() != null) {
      spec.setCompute(
          new ComputeSpec()
              .cpus(properties.cpus())
              .memorySizeMb(properties.memoryMb())
              .cpuType(properties.cpuType()));
    }
    spec.setDevices(
        properties.devices().stream()
            .map(
                device ->
                    new DeviceRequest()
                        .type(device == null ? null : device.type())
                        .count(device == null || device.count() == null ? 1 : device.count()))
            .toList());
    if (!properties.networks().isEmpty()) {
      spec.setNetwork(new NetworkSpec().nics(nics(grantId, properties.networks(), path)));
    }

    VmCreateRequest request =
        new VmCreateRequest()
            .name(vm.name())
            .description(properties.description())
            .tenantDatacenterGrantId(grantId)
            .stackId(stackId)
            .tags(properties.tags())
            .moveWhileRunning(properties.moveWhileRunning())
            .customization(properties.customization())
            .spec(spec);
    if (properties.template() != null) {
      UUID fixed = templateIds.get(properties.template());
      request.setContentItemId(
          fixed != null
              ? references.fixedTemplate(fixed, properties.template())
              : references.template(tenantId, properties.template()));
    }
    if (properties.profile() != null) {
      request.setComputeProfileId(references.profile(tenantId, grantId, properties.profile()));
    }
    // The API checks these limits on a request body. This request does not come from one.
    for (ConstraintViolation<VmCreateRequest> violation : validator.validate(request)) {
      throw new IllegalArgumentException(
          path + ": " + violation.getPropertyPath() + " " + violation.getMessage());
    }
    return request;
  }

  private List<NicSpec> nics(UUID grantId, List<Network> networks, String path) {
    List<NicSpec> nics = new ArrayList<>();
    for (Network network : networks) {
      if (network == null || network.subnet() == null) {
        throw new IllegalArgumentException(path + ".networks: every network needs a subnet");
      }
      SubnetEntity subnet = references.subnet(grantId, network.subnet());
      nics.add(
          new NicSpec()
              .isPrimary(nics.isEmpty())
              .subnetId(subnet.getId())
              .securityGroupIds(
                  network.securityGroups().stream()
                      .map(group -> references.securityGroup(subnet, group))
                      .toList()));
    }
    return nics;
  }

  /** The endpoint requires stack:manage. Deploying also reads the blueprint and creates VMs. */
  private void requirePermissions(UUID tenantId) {
    Authentication authentication = SecurityContextHolder.getContext().getAuthentication();
    UserPrincipal user =
        authentication != null && authentication.getPrincipal() instanceof UserPrincipal principal
            ? principal
            : null;
    for (String action : List.of(Permission.Actions.BLUEPRINT_READ, Permission.Actions.VM_MANAGE)) {
      if (user == null
          || !authorizationService.isAllowedForTenant(user, action, tenantId.toString())) {
        throw new PermissionDeniedException(action + " required");
      }
    }
  }
}
