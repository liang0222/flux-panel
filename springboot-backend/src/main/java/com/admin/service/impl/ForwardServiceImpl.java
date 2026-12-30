package com.admin.service.impl;

import com.admin.common.dto.*;
import com.admin.common.lang.R;
import com.admin.common.utils.GostUtil;
import com.admin.common.utils.JwtUtil;
import com.admin.common.utils.TcpPingDiagnosisRunner;
import com.admin.entity.*;
import com.admin.mapper.ForwardMapper;
import com.admin.service.*;
import com.alibaba.fastjson2.JSONArray;
import com.baomidou.mybatisplus.core.conditions.query.QueryWrapper;
import com.baomidou.mybatisplus.spring.service.impl.ServiceImpl;
import com.alibaba.fastjson2.JSONObject;
import lombok.Data;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.BeanUtils;
import org.springframework.context.annotation.Lazy;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

import jakarta.annotation.Resource;
import java.util.*;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.stream.Collectors;

/**
 * <p>
 * 端口转发服务实现类
 * </p>
 *
 * @author QAQ
 * @since 2025-06-03
 */
@Slf4j
@Service
public class ForwardServiceImpl extends ServiceImpl<ForwardMapper, Forward> implements ForwardService {

    private static final long BYTES_TO_GB = 1024L * 1024L * 1024L;
    private static final int MAX_PARALLEL_NODE_COMMANDS = 32;
    private static final int MAX_FORWARD_BATCH_SIZE = 100;

    @Resource
    @Lazy
    private TunnelService tunnelService;

    @Resource
    UserTunnelService userTunnelService;

    @Resource
    UserService userService;

    @Resource
    NodeService nodeService;

    @Resource
    ChainTunnelService chainTunnelService;

    @Resource
    ForwardPortService forwardPortService;

    @Resource
    private PlatformTransactionManager transactionManager;

    @Override
    public R getAllForwards() {
        UserInfo currentUser = getCurrentUserInfo();
        List<ForwardWithTunnelDto> forwardList;
        if (currentUser.getRoleId() != 0) {
            forwardList = baseMapper.selectForwardsWithTunnelByUserId(currentUser.getUserId());
        } else {
            forwardList = baseMapper.selectAllForwardsWithTunnel();
        }

        // 批量预加载关联数据：原来在循环内逐个 getById/list，N 条转发会产生
        // N(隧道) + N(端口列表) + N*P(节点) 次 SQL；改为 3 次批量查询后在内存中
        // 组装，查询结果、字段取值和最终返回结构完全不变。
        Map<Long, Tunnel> tunnelMap = new HashMap<>();
        Map<Long, List<ForwardPort>> portsByForward = new HashMap<>();
        Map<Long, Node> nodeMap = new HashMap<>();

        Set<Long> tunnelIds = forwardList.stream()
                .map(ForwardWithTunnelDto::getTunnelId)
                .filter(Objects::nonNull)
                .map(Integer::longValue)
                .collect(Collectors.toSet());
        if (!tunnelIds.isEmpty()) {
            for (Tunnel t : tunnelService.listByIds(tunnelIds)) {
                tunnelMap.put(t.getId(), t);
            }
        }

        Set<Long> forwardIds = forwardList.stream()
                .map(ForwardWithTunnelDto::getId)
                .filter(Objects::nonNull)
                .collect(Collectors.toSet());
        if (!forwardIds.isEmpty()) {
            List<ForwardPort> allPorts = forwardPortService.list(
                    new QueryWrapper<ForwardPort>().in("forward_id", forwardIds)
            );
            for (ForwardPort fp : allPorts) {
                portsByForward.computeIfAbsent(fp.getForwardId(), k -> new ArrayList<>()).add(fp);
            }
            Set<Long> nodeIds = allPorts.stream()
                    .map(ForwardPort::getNodeId)
                    .filter(Objects::nonNull)
                    .collect(Collectors.toSet());
            if (!nodeIds.isEmpty()) {
                for (Node n : nodeService.listByIds(nodeIds)) {
                    nodeMap.put(n.getId(), n);
                }
            }
        }

        // 填充入口IP和端口信息
        for (ForwardWithTunnelDto forward : forwardList) {
            // 获取隧道信息
            Tunnel tunnel = forward.getTunnelId() == null
                    ? null
                    : tunnelMap.get(forward.getTunnelId().longValue());
            if (tunnel == null) continue;

            // 获取该转发的所有ForwardPort记录
            List<ForwardPort> forwardPorts = portsByForward.getOrDefault(forward.getId(), Collections.emptyList());

            if (forwardPorts.isEmpty()) continue;

            // 判断是否使用隧道的inIp
            boolean useTunnelInIp = tunnel.getInIp() != null && !tunnel.getInIp().trim().isEmpty();

            Set<String> ipPortSet = new LinkedHashSet<>();

            if (useTunnelInIp) {
                // 使用隧道的inIp（求笛卡尔积）
                List<String> ipList = new ArrayList<>();
                List<Integer> portList = new ArrayList<>();
                
                String[] tunnelInIps = tunnel.getInIp().split(",");
                for (String ip : tunnelInIps) {
                    if (ip != null && !ip.trim().isEmpty()) {
                        ipList.add(ip.trim());
                    }
                }
                
                // 收集所有端口
                for (ForwardPort forwardPort : forwardPorts) {
                    if (forwardPort.getPort() != null) {
                        portList.add(forwardPort.getPort());
                    }
                }
                
                // 去重
                List<String> uniqueIps = ipList.stream().distinct().toList();
                List<Integer> uniquePorts = portList.stream().distinct().toList();
                
                // 组合 IP:Port（笛卡尔积）
                for (String ip : uniqueIps) {
                    for (Integer port : uniquePorts) {
                        ipPortSet.add(ip + ":" + port);
                    }
                }
                
                // inPort设置为第一个端口（用于向后兼容）
                if (!uniquePorts.isEmpty()) {
                    forward.setInPort(uniquePorts.getFirst());
                }
            } else {
                // 使用节点的serverIp（一对一，不求笛卡尔积）
                for (ForwardPort forwardPort : forwardPorts) {
                    Node node = nodeMap.get(forwardPort.getNodeId());
                    if (node != null && node.getServerIp() != null && forwardPort.getPort() != null) {
                        ipPortSet.add(node.getServerIp() + ":" + forwardPort.getPort());
                    }
                }
                
                // inPort设置为第一个端口（用于向后兼容）
                if (!forwardPorts.isEmpty() && forwardPorts.getFirst().getPort() != null) {
                    forward.setInPort(forwardPorts.getFirst().getPort());
                }
            }

            // 设置入口IP
            if (!ipPortSet.isEmpty()) {
                forward.setInIp(String.join(",", ipPortSet));
            }
        }

        return R.ok(forwardList);
    }

    @Override
    public synchronized R createForward(ForwardDto forwardDto) {
        UserInfo currentUser = getCurrentUserInfo();

        Tunnel tunnel = validateTunnel(forwardDto.getTunnelId());
        if (tunnel == null) {
            return R.err("隧道不存在");
        }

        if (tunnel.getStatus() != 1) {
            return R.err("隧道已禁用，无法创建转发");
        }

        UserPermissionResult permissionResult = checkUserPermissions(currentUser, tunnel, true);
        if (permissionResult.isHasError()) {
            return R.err(permissionResult.getErrorMessage());
        }
        Forward forward = new Forward();
        BeanUtils.copyProperties(forwardDto, forward);
        forward.setStatus(1);
        forward.setUserId(currentUser.getUserId());
        forward.setUserName(currentUser.getUserName());
        forward.setCreatedTime(System.currentTimeMillis());
        forward.setUpdatedTime(System.currentTimeMillis());
        List<JSONObject> success = new ArrayList<>();
        List<ChainTunnel> chainTunnels = chainTunnelService.list(new QueryWrapper<ChainTunnel>().eq("tunnel_id", tunnel.getId()).eq("chain_type", 1));
        chainTunnels = get_port(chainTunnels, forwardDto.getInPort(), 0L);
        this.save(forward);

        for (ChainTunnel chainTunnel : chainTunnels) {

            ForwardPort forwardPort = new ForwardPort();
            forwardPort.setForwardId(forward.getId());
            forwardPort.setNodeId(chainTunnel.getNodeId());
            forwardPort.setPort(chainTunnel.getPort());
            forwardPortService.save(forwardPort);
            String serviceName = buildServiceName(forward.getId(), forward.getUserId(), permissionResult.getUserTunnel());
            Integer limiter = permissionResult.getLimiter();

            Node node = nodeService.getById(chainTunnel.getNodeId());
            if (node == null) {
                // 修复：原实现在此直接 return，此时 forward / forward_port 已落库、
                // 前面节点上的 service 也已建立，全部残留。改为与下发失败一致的回滚。
                this.removeById(forward.getId());
                forwardPortService.remove(new QueryWrapper<ForwardPort>().eq("forward_id", forward.getId()));
                rollbackCreatedServices(success);
                return R.err("部分节点不存在");
            }
            GostDto gostDto = GostUtil.AddAndUpdateService(serviceName, limiter, node, forward, forwardPort, tunnel, "AddService");
            if (Objects.equals(gostDto.getMsg(), "OK")) {
                JSONObject data = new JSONObject();
                data.put("node_id", node.getId());
                data.put("name", serviceName);
                success.add(data);
            } else {
                this.removeById(forward.getId());
                forwardPortService.remove(new QueryWrapper<ForwardPort>().eq("forward_id", forward.getId()));
                // 修复：原实现把 return 写在了回滚循环体内，多入口节点时只回滚第一个已建 service，
                // 其余节点上的 service 会残留。这里先回滚全部已成功的节点，再统一返回错误。
                rollbackCreatedServices(success);
                return R.err(gostDto.getMsg());
            }

        }
        return R.ok();
    }

    @Override
    public synchronized R createForwardsBatch(List<ForwardDto> forwardDtos) {
        if (forwardDtos == null || forwardDtos.isEmpty()) {
            return R.err("没有可导入的转发数据");
        }
        if (forwardDtos.size() > MAX_FORWARD_BATCH_SIZE) {
            return R.err("每批最多导入100条转发，请分批提交");
        }

        List<ForwardBatchCreateResultDto> results = new ArrayList<>(forwardDtos.size());
        for (int i = 0; i < forwardDtos.size(); i++) {
            results.add(new ForwardBatchCreateResultDto(i));
        }

        Integer tunnelId = null;
        for (ForwardDto item : forwardDtos) {
            if (item != null && item.getTunnelId() != null) {
                tunnelId = item.getTunnelId();
                break;
            }
        }
        if (tunnelId == null) {
            return R.err("隧道ID不能为空");
        }

        UserInfo currentUser = getCurrentUserInfo();
        Tunnel tunnel = validateTunnel(tunnelId);
        if (tunnel == null) {
            return R.err("隧道不存在");
        }
        if (tunnel.getStatus() != 1) {
            return R.err("隧道已禁用，无法创建转发");
        }

        UserTunnel userTunnel = null;
        Integer limiter = null;
        long userQuota = Long.MAX_VALUE;
        long tunnelQuota = Long.MAX_VALUE;
        if (currentUser.getRoleId() != 0) {
            User user = userService.getById(currentUser.getUserId());
            if (user == null) {
                return R.err("用户不存在");
            }
            if (!Objects.equals(user.getStatus(), 1)) {
                return R.err("用户已被禁用");
            }
            if (user.getExpTime() != null && user.getExpTime() <= System.currentTimeMillis()) {
                return R.err("当前账号已到期");
            }
            userTunnel = getUserTunnel(currentUser.getUserId(), tunnelId);
            if (userTunnel == null) {
                return R.err("你没有该隧道权限");
            }
            if (userTunnel.getStatus() != 1) {
                return R.err("隧道被禁用");
            }
            if (userTunnel.getExpTime() != null && userTunnel.getExpTime() <= System.currentTimeMillis()) {
                return R.err("该隧道权限已到期");
            }
            if (user.getFlow() <= 0) {
                return R.err("用户总流量已用完");
            }
            if (userTunnel.getFlow() <= 0) {
                return R.err("该隧道流量已用完");
            }

            limiter = userTunnel.getSpeedId();
            userQuota = (long) user.getNum() - this.count(new QueryWrapper<Forward>()
                    .eq("user_id", currentUser.getUserId()));
            tunnelQuota = (long) userTunnel.getNum() - this.count(new QueryWrapper<Forward>()
                    .eq("user_id", currentUser.getUserId())
                    .eq("tunnel_id", tunnelId));
        }

        List<ChainTunnel> ingressTunnels = chainTunnelService.list(new QueryWrapper<ChainTunnel>()
                .eq("tunnel_id", tunnelId)
                .eq("chain_type", 1));
        if (ingressTunnels.isEmpty()) {
            return R.err("该隧道没有入口节点，无法分配端口");
        }

        List<Long> nodeIds = ingressTunnels.stream()
                .map(ChainTunnel::getNodeId)
                .filter(Objects::nonNull)
                .distinct()
                .toList();
        if (nodeIds.isEmpty()) {
            return R.err("该隧道没有入口节点，无法分配端口");
        }
        Map<Long, Node> nodesById = nodeService.listByIds(nodeIds).stream()
                .collect(Collectors.toMap(Node::getId, node -> node, (first, ignored) -> first));
        if (nodesById.size() != nodeIds.size()) {
            return R.err("部分节点不存在");
        }

        Map<Long, LinkedHashSet<Integer>> availablePortsByNode;
        Set<Long> atomicBatchNodes = new HashSet<>();
        try {
            availablePortsByNode = loadBatchAvailablePorts(nodeIds, nodesById, atomicBatchNodes);
        } catch (RuntimeException e) {
            log.warn("批量导入读取入口节点端口失败", e);
            return R.err(e.getMessage() == null ? "读取入口节点端口失败" : e.getMessage());
        }

        List<BatchForwardPlan> plans = new ArrayList<>();
        long acceptedCount = 0;
        for (int i = 0; i < forwardDtos.size(); i++) {
            ForwardDto input = forwardDtos.get(i);
            ForwardBatchCreateResultDto result = results.get(i);
            if (input == null || !Objects.equals(input.getTunnelId(), tunnelId)) {
                result.setMessage("批量数据的隧道不一致");
                continue;
            }
            if (input.getName() == null || input.getName().trim().isEmpty()
                    || input.getRemoteAddr() == null || input.getRemoteAddr().trim().isEmpty()) {
                result.setMessage("目标地址和转发名称不能为空");
                continue;
            }
            if (input.getInPort() != null && (input.getInPort() < 1 || input.getInPort() > 65535)) {
                result.setMessage("入口端口格式错误，应为1-65535之间的数字");
                continue;
            }
            if (acceptedCount >= userQuota) {
                result.setMessage("用户总转发数量已达上限");
                continue;
            }
            if (acceptedCount >= tunnelQuota) {
                result.setMessage("该隧道转发数量已达上限");
                continue;
            }

            PortAllocation allocation = allocateBatchPorts(availablePortsByNode, nodeIds, input.getInPort());
            if (allocation.error != null) {
                result.setMessage(allocation.error);
                continue;
            }

            Forward forward = new Forward();
            BeanUtils.copyProperties(input, forward);
            forward.setName(input.getName().trim());
            forward.setRemoteAddr(input.getRemoteAddr().trim());
            forward.setStrategy(input.getStrategy() == null ? "fifo" : input.getStrategy());
            // Reserve ports durably before node communication. Uncertain failures
            // retain a paused record so a retry cannot silently reuse its ports.
            forward.setStatus(0);
            forward.setUserId(currentUser.getUserId());
            forward.setUserName(currentUser.getUserName());
            forward.setCreatedTime(System.currentTimeMillis());
            forward.setUpdatedTime(System.currentTimeMillis());
            plans.add(new BatchForwardPlan(i, forward, allocation.ports));
            acceptedCount++;
        }

        if (plans.isEmpty()) {
            return R.ok(results);
        }

        try {
            new TransactionTemplate(transactionManager).executeWithoutResult(status -> {
                List<ForwardPort> portsToSave = new ArrayList<>();
                for (BatchForwardPlan plan : plans) {
                    // SQLite generated keys are assigned per insert within one
                    // transaction, avoiding a disk commit for every row.
                    if (!this.save(plan.forward) || plan.forward.getId() == null) {
                        throw new IllegalStateException("保存转发记录失败");
                    }
                    for (Map.Entry<Long, Integer> port : plan.portsByNode.entrySet()) {
                        ForwardPort forwardPort = new ForwardPort();
                        forwardPort.setForwardId(plan.forward.getId());
                        forwardPort.setNodeId(port.getKey());
                        forwardPort.setPort(port.getValue());
                        portsToSave.add(forwardPort);
                        plan.forwardPortsByNode.put(port.getKey(), forwardPort);
                    }
                }
                if (!forwardPortService.saveBatch(portsToSave)) {
                    throw new IllegalStateException("保存入口端口失败");
                }
            });
        } catch (RuntimeException e) {
            log.error("批量导入保存记录失败", e);
            markBatchPlansFailed(plans, results, "保存转发记录失败，本批未下发节点");
            return R.ok(results);
        }

        // Older agents can leak parsed listeners on a failed multi-service
        // command. Keep their per-forward path until they advertise atomic
        // batch creation, while still parallelizing node requests.
        if (!atomicBatchNodes.containsAll(nodeIds)) {
            retryBatchPlansIndividually(plans, results, nodeIds, nodesById, tunnel, userTunnel, limiter);
            return R.ok(results);
        }

        Map<Long, List<BatchForwardPlan>> attemptedByNode = new LinkedHashMap<>();
        for (Long nodeId : nodeIds) {
            List<BatchForwardPlan> nodePlans = plans.stream()
                    .filter(plan -> plan.portsByNode.containsKey(nodeId))
                    .toList();
            if (nodePlans.isEmpty()) {
                continue;
            }
            attemptedByNode.put(nodeId, nodePlans);
        }

        Map<Long, NodeBatchResult> nodeResults;
        try {
            nodeResults = addBatchServicesByNode(attemptedByNode, nodesById, tunnel, userTunnel, limiter);
        } catch (RuntimeException e) {
            boolean cleaned = rollbackBatchServices(attemptedByNode, userTunnel);
            finishFailedBatch(plans, results, cleaned, "节点下发异常: " + safeErrorMessage(e));
            return R.ok(results);
        }

        NodeBatchResult failedNode = nodeResults.values().stream()
                .filter(result -> !isSuccessfulNodeCommand(result.response()))
                .findFirst()
                .orElse(null);
        if (failedNode != null) {
            String failureMessage = failedNode.error() != null
                    ? failedNode.error()
                    : failedNode.response() == null || failedNode.response().getMsg() == null
                            ? "节点无响应"
                            : failedNode.response().getMsg();
            boolean cleaned = rollbackBatchServices(attemptedByNode, userTunnel);
            if (cleaned && failedNode.response() != null && Objects.equals(failedNode.response().getCode(), 1)) {
                retryBatchPlansIndividually(plans, results, nodeIds, nodesById, tunnel, userTunnel, limiter);
            } else {
                finishFailedBatch(plans, results, cleaned, failureMessage);
            }
            return R.ok(results);
        }

        if (!activateBatchPlans(plans)) {
            boolean cleaned = rollbackBatchServices(attemptedByNode, userTunnel);
            finishFailedBatch(plans, results, cleaned, "节点已响应，但保存启用状态失败");
            return R.ok(results);
        }
        markBatchPlansSuccessful(plans, results);
        return R.ok(results);
    }

    private Map<Long, NodeBatchResult> addBatchServicesByNode(
            Map<Long, List<BatchForwardPlan>> plansByNode,
            Map<Long, Node> nodesById,
            Tunnel tunnel,
            UserTunnel userTunnel,
            Integer limiter) {
        List<Map.Entry<Long, List<BatchForwardPlan>>> entries = new ArrayList<>(plansByNode.entrySet());
        Map<Long, NodeBatchResult> resultsByNode = new LinkedHashMap<>();
        int poolSize = Math.min(MAX_PARALLEL_NODE_COMMANDS, entries.size());

        try (ExecutorService executor = Executors.newFixedThreadPool(Math.max(1, poolSize))) {
            List<Future<NodeBatchResult>> futures = new ArrayList<>(entries.size());
            for (Map.Entry<Long, List<BatchForwardPlan>> entry : entries) {
                Long nodeId = entry.getKey();
                List<BatchForwardPlan> nodePlans = entry.getValue();
                futures.add(executor.submit(() -> {
                    List<Forward> forwards = nodePlans.stream().map(plan -> plan.forward).toList();
                    Map<Long, ForwardPort> forwardPorts = nodePlans.stream()
                            .collect(Collectors.toMap(
                                    plan -> plan.forward.getId(),
                                    plan -> plan.forwardPortsByNode.get(nodeId)));
                    try {
                        GostDto response = GostUtil.AddAndUpdateServices(
                                limiter, nodesById.get(nodeId), forwards, forwardPorts, tunnel, userTunnel, "AddService");
                        return new NodeBatchResult(nodeId, response, null);
                    } catch (RuntimeException e) {
                        return new NodeBatchResult(nodeId, null, safeErrorMessage(e));
                    }
                }));
            }

            for (Future<NodeBatchResult> future : futures) {
                NodeBatchResult result = future.get();
                resultsByNode.put(result.nodeId(), result);
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException("等待节点批量创建被中断", e);
        } catch (ExecutionException e) {
            throw new IllegalStateException("节点批量创建任务失败", e.getCause());
        }
        return resultsByNode;
    }

    private boolean isSuccessfulNodeCommand(GostDto response) {
        return response != null && Objects.equals(response.getMsg(), "OK");
    }

    private boolean activateBatchPlans(List<BatchForwardPlan> plans) {
        if (plans.isEmpty()) {
            return true;
        }
        try {
            Boolean updated = new TransactionTemplate(transactionManager).execute(status -> {
                long updatedTime = System.currentTimeMillis();
                List<Forward> forwards = new ArrayList<>(plans.size());
                for (BatchForwardPlan plan : plans) {
                    plan.forward.setStatus(1);
                    plan.forward.setUpdatedTime(updatedTime);
                    forwards.add(plan.forward);
                }
                boolean updatedAll = this.updateBatchById(forwards);
                if (!updatedAll) {
                    status.setRollbackOnly();
                }
                return updatedAll;
            });
            return Boolean.TRUE.equals(updated);
        } catch (RuntimeException e) {
            log.error("批量导入更新转发状态失败", e);
            return false;
        }
    }

    private void markBatchPlansSuccessful(
            List<BatchForwardPlan> plans, List<ForwardBatchCreateResultDto> results) {
        for (BatchForwardPlan plan : plans) {
            ForwardBatchCreateResultDto result = results.get(plan.index);
            result.setSuccess(true);
            result.setMessage("创建成功");
            result.setForwardName(plan.forward.getName());
        }
    }

    @Override
    public R updateForward(ForwardUpdateDto forwardUpdateDto) {
        // 1. 获取当前用户信息
        UserInfo currentUser = getCurrentUserInfo();


        // 2. 检查转发是否存在
        Forward existForward = validateForwardExists(forwardUpdateDto.getId(), currentUser);
        if (existForward == null) {
            return R.err("转发不存在");
        }


        Tunnel tunnel = validateTunnel(existForward.getTunnelId());
        if (tunnel == null) {
            return R.err("隧道不存在");
        }

        UserPermissionResult permissionResult = checkUserPermissions(currentUser, tunnel, true);
        if (permissionResult.isHasError()) {
            return R.err(permissionResult.getErrorMessage());
        }

        UserTunnel userTunnel;
        if (currentUser.getRoleId() != 0) {
            userTunnel = getUserTunnel(currentUser.getUserId(), tunnel.getId().intValue());
            if (userTunnel == null) {
                return R.err("你没有该隧道权限");
            }
        } else {
            // 管理员用户也需要获取UserTunnel（如果存在的话），用于构建正确的服务名称
            // 通过forward记录获取原始的用户ID
            userTunnel = getUserTunnel(existForward.getUserId(), tunnel.getId().intValue());
        }

        existForward.setRemoteAddr(forwardUpdateDto.getRemoteAddr());
        existForward.setName(forwardUpdateDto.getName());
        existForward.setStrategy(forwardUpdateDto.getStrategy());
        existForward.setStatus(1);
        this.updateById(existForward);


        List<ChainTunnel> chainTunnels = chainTunnelService.list(new QueryWrapper<ChainTunnel>().eq("tunnel_id", tunnel.getId()).eq("chain_type", 1));

        // 自己占用的应该不算
        chainTunnels = get_port(chainTunnels, forwardUpdateDto.getInPort(), existForward.getId());



        for (ChainTunnel chainTunnel : chainTunnels) {
            String serviceName = buildServiceName(existForward.getId(), existForward.getUserId(), userTunnel);
            Integer limiter = permissionResult.getLimiter();
            Node node = nodeService.getById(chainTunnel.getNodeId());
            if (node == null) {
                return R.err("部分节点不存在");
            }
            ForwardPort forwardPort = forwardPortService.getOne(new QueryWrapper<ForwardPort>().eq("forward_id", existForward.getId()).eq("node_id", node.getId()));
            if (forwardPort == null) {
                return R.err("部分节点不存在1");
            }
            forwardPort.setPort(chainTunnel.getPort());
            forwardPortService.updateById(forwardPort);
            GostDto gostDto = GostUtil.AddAndUpdateService(serviceName, limiter, node, existForward, forwardPort, tunnel, "UpdateService");
            if (!Objects.equals(gostDto.getMsg(), "OK")) return R.err(gostDto.getMsg());
        }

        return R.ok();
    }

    @Override
    public R deleteForward(Long id) {

        // 1. 获取当前用户信息
        UserInfo currentUser = getCurrentUserInfo();


        // 2. 检查转发是否存在
        Forward forward = validateForwardExists(id, currentUser);
        if (forward == null) {
            return R.err("转发不存在");
        }


        Tunnel tunnel = validateTunnel(forward.getTunnelId());
        if (tunnel == null) {
            return R.err("隧道不存在");
        }

        UserPermissionResult permissionResult = checkUserPermissions(currentUser, tunnel, false);
        if (permissionResult.isHasError()) {
            return R.err(permissionResult.getErrorMessage());
        }
        UserTunnel userTunnel = null;
        if (currentUser.getRoleId() != 0) {
            userTunnel = getUserTunnel(currentUser.getUserId(), tunnel.getId().intValue());
            if (userTunnel == null) {
                return R.err("你没有该隧道权限");
            }
        } else {
            // 管理员用户也需要获取UserTunnel（如果存在的话），用于构建正确的服务名称
            // 通过forward记录获取原始的用户ID
            userTunnel = getUserTunnel(forward.getUserId(), tunnel.getId().intValue());
        }

        List<ChainTunnel> chainTunnels = chainTunnelService.list(new QueryWrapper<ChainTunnel>().eq("tunnel_id", tunnel.getId()).eq("chain_type", 1));
        for (ChainTunnel chainTunnel : chainTunnels) {

            String serviceName = buildServiceName(forward.getId(), forward.getUserId(), userTunnel);
            Node node = nodeService.getById(chainTunnel.getNodeId());
            if (node == null) {
                return R.err("部分节点不存在");
            }

            JSONArray services = new JSONArray();
            services.add(serviceName + "_tcp");
            services.add(serviceName + "_udp");
            GostUtil.DeleteService(node.getId(), services);
        }
        forwardPortService.remove(new QueryWrapper<ForwardPort>().eq("forward_id", id));
        this.removeById(id);
        return R.ok();
    }

    @Override
    public R deleteForwardsBatch(List<Long> ids) {
        if (ids == null || ids.isEmpty() || ids.size() > MAX_FORWARD_BATCH_SIZE) {
            return R.err("每批请选择 1 至 " + MAX_FORWARD_BATCH_SIZE + " 条转发");
        }
        if (ids.stream().anyMatch(id -> id == null || id <= 0)) {
            return R.err("转发 ID 无效");
        }

        UserInfo currentUser = getCurrentUserInfo();
        Set<Long> requested = new LinkedHashSet<>(ids);
        List<Forward> forwards = list(new QueryWrapper<Forward>().in("id", requested)
                .eq(currentUser.getRoleId() != 0, "user_id", currentUser.getUserId()));

        // 同一隧道上不同用户的服务名包含各自的 user_tunnel ID。
        record Group(Integer userId, Integer tunnelId) {}
        Map<Group, List<Forward>> groups = forwards.stream().collect(Collectors.groupingBy(
                f -> new Group(f.getUserId(), f.getTunnelId()), LinkedHashMap::new, Collectors.toList()));
        Map<Long, ForwardBatchDeleteResultDto> results = new LinkedHashMap<>();
        for (Long id : requested) {
            results.put(id, new ForwardBatchDeleteResultDto(id, false, "转发不存在或无权删除"));
        }
        for (List<Forward> group : groups.values()) {
            List<Long> groupIds = group.stream().map(Forward::getId).toList();
            R result;
            try {
                result = deleteForwardGroup(currentUser, group.getFirst(), groupIds);
            } catch (RuntimeException e) {
                log.error("批量删除转发失败，forwardIds={}", groupIds, e);
                result = R.err("删除失败，请刷新后重试");
            }
            for (Long id : groupIds) {
                results.put(id, new ForwardBatchDeleteResultDto(id, result.getCode() == 0, result.getMsg()));
            }
        }
        return R.ok(List.copyOf(results.values()));
    }

    private R deleteForwardGroup(UserInfo currentUser, Forward first, List<Long> ids) {
        Tunnel tunnel = validateTunnel(first.getTunnelId());
        if (tunnel == null) {
            return R.err("隧道不存在");
        }
        UserPermissionResult permission = checkUserPermissions(currentUser, tunnel, false);
        if (permission.isHasError()) {
            return R.err(permission.getErrorMessage());
        }
        UserTunnel userTunnel = currentUser.getRoleId() == 0
                ? getUserTunnel(first.getUserId(), first.getTunnelId()) : permission.getUserTunnel();
        JSONArray services = new JSONArray();
        for (Long id : ids) {
            String name = buildServiceName(id, first.getUserId(), userTunnel);
            services.add(name + "_tcp");
            services.add(name + "_udp");
        }
        Map<Long, JSONArray> servicesByNode = new LinkedHashMap<>();
        for (ChainTunnel entry : chainTunnelService.list(new QueryWrapper<ChainTunnel>()
                .eq("tunnel_id", tunnel.getId()).eq("chain_type", 1))) {
            servicesByNode.put(entry.getNodeId(), services);
        }
        // 先等待所有入口确认，避免离线或超时时释放仍在使用的端口。
        if (servicesByNode.isEmpty() || !deleteServicesByNode(servicesByNode)) {
            return R.err("入口节点未确认删除，已保留转发和端口，请检查节点后重试");
        }
        if (!removeBatchRecords(ids)) {
            return R.err("节点服务已清理，删除转发记录失败，请刷新后重试");
        }
        return R.ok();
    }

    @Override
    public R pauseForward(Long id) {
        return changeForwardStatus(id, 0, "PauseService");
    }

    @Override
    public R resumeForward(Long id) {
        return changeForwardStatus(id, 1, "ResumeService");
    }

    @Override
    public R forceDeleteForward(Long id) {
        UserInfo currentUser = getCurrentUserInfo();
        Forward forward = validateForwardExists(id, currentUser);
        if (forward == null) {
            return R.err("端口转发不存在");
        }
        this.removeById(id);
        forwardPortService.remove(new QueryWrapper<ForwardPort>().eq("forward_id", id));
        return R.ok();
    }

    @Override
    public R diagnoseForward(Long id) {
        // 1. 获取当前用户信息
        UserInfo currentUser = getCurrentUserInfo();

        // 2. 检查转发是否存在且用户有权限访问
        Forward forward = validateForwardExists(id, currentUser);
        if (forward == null) {
            return R.err("转发不存在");
        }

        // 3. 获取隧道信息
        Tunnel tunnel = validateTunnel(forward.getTunnelId());
        if (tunnel == null) {
            return R.err("隧道不存在");
        }

        // 4. 获取隧道的ChainTunnel信息
        List<ChainTunnel> chainTunnels = chainTunnelService.list(
                new QueryWrapper<ChainTunnel>().eq("tunnel_id", tunnel.getId())
        );

        if (chainTunnels.isEmpty()) {
            return R.err("隧道配置不完整");
        }

        // 分类节点
        List<ChainTunnel> inNodes = chainTunnels.stream()
                .filter(ct -> ct.getChainType() == 1)
                .toList();

        Map<Integer, List<ChainTunnel>> chainNodesMap = chainTunnels.stream()
                .filter(ct -> ct.getChainType() == 2)
                .collect(Collectors.groupingBy(
                        ct -> ct.getInx() != null ? ct.getInx() : 0,
                        Collectors.toList()
                ));

        List<List<ChainTunnel>> chainNodesList = chainNodesMap.entrySet().stream()
                .sorted(Map.Entry.comparingByKey())
                .map(Map.Entry::getValue)
                .toList();

        List<ChainTunnel> outNodes = chainTunnels.stream()
                .filter(ct -> ct.getChainType() == 3)
                .toList();

        List<DiagnosisResult> results = new ArrayList<>();
        String[] remoteAddresses = forward.getRemoteAddr().split(",");

        // 根据隧道类型执行不同的诊断策略
        if (tunnel.getType() == 1) {
            // 端口转发：入口节点直接TCP ping目标地址
            for (ChainTunnel inNode : inNodes) {
                Node node = nodeService.getById(inNode.getNodeId());
                if (node != null) {
                    for (String remoteAddress : remoteAddresses) {
                        String targetIp = extractIpFromAddress(remoteAddress);
                        int targetPort = extractPortFromAddress(remoteAddress);
                        if (targetIp != null && targetPort != -1) {
                            DiagnosisResult result = performTcpPingDiagnosisWithConnectionCheck(
                                    node, targetIp, targetPort,
                                    "入口(" + node.getName() + ")->目标(" + remoteAddress + ")"
                            );
                            result.setFromChainType(1);
                            results.add(result);
                        }
                    }
                }
            }
        } else if (tunnel.getType() == 2) {
            // 隧道转发：测试完整链路
            // 1. 入口->第一跳（或出口）
            for (ChainTunnel inNode : inNodes) {
                Node fromNode = nodeService.getById(inNode.getNodeId());

                if (fromNode != null) {
                    if (!chainNodesList.isEmpty()) {
                        for (ChainTunnel firstChainNode : chainNodesList.getFirst()) {
                            Node toNode = nodeService.getById(firstChainNode.getNodeId());
                            if (toNode != null) {
                                DiagnosisResult result = performTcpPingDiagnosisWithConnectionCheck(
                                        fromNode, toNode.getServerIp(), firstChainNode.getPort(),
                                        "入口(" + fromNode.getName() + ")->第1跳(" + toNode.getName() + ")"
                                );
                                result.setFromChainType(1);
                                result.setToChainType(2);
                                result.setToInx(firstChainNode.getInx());
                                results.add(result);
                            }
                        }
                    } else if (!outNodes.isEmpty()) {
                        for (ChainTunnel outNode : outNodes) {
                            Node toNode = nodeService.getById(outNode.getNodeId());
                            if (toNode != null) {
                                DiagnosisResult result = performTcpPingDiagnosisWithConnectionCheck(
                                        fromNode, toNode.getServerIp(), outNode.getPort(),
                                        "入口(" + fromNode.getName() + ")->出口(" + toNode.getName() + ")"
                                );
                                result.setFromChainType(1);
                                result.setToChainType(3);
                                results.add(result);
                            }
                        }
                    }
                }
            }

            // 2. 链路测试
            for (int i = 0; i < chainNodesList.size(); i++) {
                List<ChainTunnel> currentHop = chainNodesList.get(i);

                for (ChainTunnel currentNode : currentHop) {
                    Node fromNode = nodeService.getById(currentNode.getNodeId());

                    if (fromNode != null) {
                        if (i + 1 < chainNodesList.size()) {
                            for (ChainTunnel nextNode : chainNodesList.get(i + 1)) {
                                Node toNode = nodeService.getById(nextNode.getNodeId());
                                if (toNode != null) {
                                    DiagnosisResult result = performTcpPingDiagnosisWithConnectionCheck(
                                            fromNode, toNode.getServerIp(), nextNode.getPort(),
                                            "第" + (i + 1) + "跳(" + fromNode.getName() + ")->第" + (i + 2) + "跳(" + toNode.getName() + ")"
                                    );
                                    result.setFromChainType(2);
                                    result.setFromInx(currentNode.getInx());
                                    result.setToChainType(2);
                                    result.setToInx(nextNode.getInx());
                                    results.add(result);
                                }
                            }
                        } else if (!outNodes.isEmpty()) {
                            for (ChainTunnel outNode : outNodes) {
                                Node toNode = nodeService.getById(outNode.getNodeId());
                                if (toNode != null) {
                                    DiagnosisResult result = performTcpPingDiagnosisWithConnectionCheck(
                                            fromNode, toNode.getServerIp(), outNode.getPort(),
                                            "第" + (i + 1) + "跳(" + fromNode.getName() + ")->出口(" + toNode.getName() + ")"
                                    );
                                    result.setFromChainType(2);
                                    result.setFromInx(currentNode.getInx());
                                    result.setToChainType(3);
                                    results.add(result);
                                }
                            }
                        }
                    }
                }
            }

            // 3. 出口->目标地址
            for (ChainTunnel outNode : outNodes) {
                Node node = nodeService.getById(outNode.getNodeId());
                if (node != null) {
                    for (String remoteAddress : remoteAddresses) {
                        String targetIp = extractIpFromAddress(remoteAddress);
                        int targetPort = extractPortFromAddress(remoteAddress);
                        if (targetIp != null && targetPort != -1) {
                            DiagnosisResult result = performTcpPingDiagnosisWithConnectionCheck(
                                    node, targetIp, targetPort,
                                    "出口(" + node.getName() + ")->目标(" + remoteAddress + ")"
                            );
                            result.setFromChainType(3);
                            results.add(result);
                        }
                    }
                }
            }
        }

        // 构建诊断报告
        Map<String, Object> diagnosisReport = new HashMap<>();
        diagnosisReport.put("forwardId", id);
        diagnosisReport.put("forwardName", forward.getName());
        diagnosisReport.put("tunnelType", tunnel.getType() == 1 ? "端口转发" : "隧道转发");
        diagnosisReport.put("results", results);
        diagnosisReport.put("timestamp", System.currentTimeMillis());

        return R.ok(diagnosisReport);
    }

    @Override
    @Transactional
    public R updateForwardOrder(Map<String, Object> params) {
        // 1. 获取当前用户信息
        UserInfo currentUser = getCurrentUserInfo();

        // 2. 验证参数
        if (!params.containsKey("forwards")) {
            return R.err("缺少forwards参数");
        }

        @SuppressWarnings("unchecked")
        List<Map<String, Object>> forwardsList = (List<Map<String, Object>>) params.get("forwards");
        if (forwardsList == null || forwardsList.isEmpty()) {
            return R.err("forwards参数不能为空");
        }

        // 3. 验证用户权限（只能更新自己的转发）
        if (currentUser.getRoleId() != 0) {
            // 普通用户只能更新自己的转发
            List<Long> forwardIds = forwardsList.stream()
                    .map(item -> Long.valueOf(item.get("id").toString()))
                    .collect(Collectors.toList());

            // 检查所有转发是否属于当前用户
            QueryWrapper<Forward> queryWrapper = new QueryWrapper<>();
            queryWrapper.in("id", forwardIds);
            queryWrapper.eq("user_id", currentUser.getUserId());

            long count = this.count(queryWrapper);
            if (count != forwardIds.size()) {
                return R.err("只能更新自己的转发排序");
            }
        }

        // 4. 批量更新排序
        List<Forward> forwardsToUpdate = new ArrayList<>();
        for (Map<String, Object> forwardData : forwardsList) {
            Long id = Long.valueOf(forwardData.get("id").toString());
            Integer inx = Integer.valueOf(forwardData.get("inx").toString());

            Forward forward = new Forward();
            forward.setId(id);
            forward.setInx(inx);
            forwardsToUpdate.add(forward);
        }

        // 5. 执行批量更新
        this.updateBatchById(forwardsToUpdate);
        return R.ok();


    }


    private R changeForwardStatus(Long id, int targetStatus, String gostMethod) {
        UserInfo currentUser = getCurrentUserInfo();
        if (currentUser.getRoleId() != 0) {
            User user = userService.getById(currentUser.getUserId());
            if (user == null) return R.err("用户不存在");
            if (user.getStatus() == 0) return R.err("用户已到期或被禁用");
        }
        Forward forward = validateForwardExists(id, currentUser);
        if (forward == null) {
            return R.err("转发不存在");
        }

        Tunnel tunnel = validateTunnel(forward.getTunnelId());
        if (tunnel == null) {
            return R.err("隧道不存在");
        }

        UserTunnel userTunnel = null;
        if (targetStatus == 1) {
            if (tunnel.getStatus() != 1) {
                return R.err("隧道已禁用，无法恢复服务");
            }
            if (currentUser.getRoleId() != 0) {
                R flowCheckResult = checkUserFlowLimits(currentUser.getUserId(), tunnel);
                if (flowCheckResult.getCode() != 0) {
                    return flowCheckResult;
                }
                userTunnel = getUserTunnel(currentUser.getUserId(), tunnel.getId().intValue());
                if (userTunnel == null) {
                    return R.err("你没有该隧道权限");
                }
                if (userTunnel.getStatus() != 1) {
                    return R.err("隧道被禁用");
                }
            }
        }
        if (currentUser.getRoleId() != 0 && userTunnel == null) {
            userTunnel = getUserTunnel(currentUser.getUserId(), tunnel.getId().intValue());
            if (userTunnel == null) {
                return R.err("你没有该隧道权限");
            }
        }

        if (userTunnel == null) {
            userTunnel = getUserTunnel(forward.getUserId(), tunnel.getId().intValue());
        }

        List<ChainTunnel> chainTunnels = chainTunnelService.list(new QueryWrapper<ChainTunnel>().eq("tunnel_id", tunnel.getId()).eq("chain_type", 1));

        for (ChainTunnel chainTunnel : chainTunnels) {
            String serviceName = buildServiceName(forward.getId(), forward.getUserId(), userTunnel);
            Node node = nodeService.getById(chainTunnel.getNodeId());
            if (node == null) {
                return R.err("部分节点不存在");
            }
            GostDto gostDto = GostUtil.PauseAndResumeService(node.getId(), serviceName, gostMethod);
            if (!Objects.equals(gostDto.getMsg(), "OK")) return R.err(gostDto.getMsg());
        }
        forward.setStatus(targetStatus);
        forward.setUpdatedTime(System.currentTimeMillis());
        this.updateById(forward);
        return R.ok();
    }

    private String extractIpFromAddress(String address) {
        if (address == null || address.trim().isEmpty()) {
            return null;
        }

        address = address.trim();

        // IPv6格式: [ipv6]:port
        if (address.startsWith("[")) {
            int closeBracket = address.indexOf(']');
            if (closeBracket > 1) {
                return address.substring(1, closeBracket);
            }
        }

        // IPv4或域名格式: ip:port 或 domain:port
        int lastColon = address.lastIndexOf(':');
        if (lastColon > 0) {
            return address.substring(0, lastColon);
        }

        // 如果没有端口，直接返回地址
        return address;
    }

    private int extractPortFromAddress(String address) {
        if (address == null || address.trim().isEmpty()) {
            return -1;
        }

        address = address.trim();

        // IPv6格式: [ipv6]:port
        if (address.startsWith("[")) {
            int closeBracket = address.indexOf(']');
            if (closeBracket > 1 && closeBracket + 1 < address.length() && address.charAt(closeBracket + 1) == ':') {
                String portStr = address.substring(closeBracket + 2);
                try {
                    return Integer.parseInt(portStr);
                } catch (NumberFormatException e) {
                    return -1;
                }
            }
        }

        // IPv4或域名格式: ip:port 或 domain:port
        int lastColon = address.lastIndexOf(':');
        if (lastColon > 0 && lastColon + 1 < address.length()) {
            String portStr = address.substring(lastColon + 1);
            try {
                return Integer.parseInt(portStr);
            } catch (NumberFormatException e) {
                return -1;
            }
        }

        // 如果没有端口，返回-1表示无法解析
        return -1;
    }

    private DiagnosisResult performTcpPingDiagnosisWithConnectionCheck(Node node, String targetIp, int port, String description) {
        return TcpPingDiagnosisRunner.run(node, targetIp, port, description);
    }

    private UserInfo getCurrentUserInfo() {
        Integer userId = JwtUtil.getUserIdFromToken();
        Integer roleId = JwtUtil.getRoleIdFromToken();
        String userName = JwtUtil.getNameFromToken();
        return new UserInfo(userId, roleId, userName);
    }

    private Tunnel validateTunnel(Integer tunnelId) {
        return tunnelService.getById(tunnelId);
    }

    private Forward validateForwardExists(Long forwardId, UserInfo currentUser) {
        Forward forward = this.getById(forwardId);
        if (forward == null) {
            return null;
        }

        // 普通用户只能操作自己的转发
        if (currentUser.getRoleId() != 0 &&
                !Objects.equals(currentUser.getUserId(), forward.getUserId())) {
            return null;
        }

        return forward;
    }

    private UserPermissionResult checkUserPermissions(UserInfo currentUser, Tunnel tunnel, boolean checkQuota) {
        if (currentUser.getRoleId() == 0) {
            return UserPermissionResult.success(null, null);
        }

        // 获取用户信息
        User userInfo = userService.getById(currentUser.getUserId());
        if (userInfo == null || Objects.equals(userInfo.getStatus(), 0)) {
            return UserPermissionResult.error("用户不存在或已禁用");
        }
        if (userInfo.getExpTime() != null && userInfo.getExpTime() <= System.currentTimeMillis()) {
            return UserPermissionResult.error("当前账号已到期");
        }

        // 检查用户隧道权限
        UserTunnel userTunnel = getUserTunnel(currentUser.getUserId(), tunnel.getId().intValue());
        if (userTunnel == null) {
            return UserPermissionResult.error("你没有该隧道权限");
        }

        if (userTunnel.getStatus() != 1) {
            return UserPermissionResult.error("隧道被禁用");
        }

        // 检查隧道权限到期时间
        if (userTunnel.getExpTime() != null && userTunnel.getExpTime() <= System.currentTimeMillis()) {
            return UserPermissionResult.error("该隧道权限已到期");
        }

        // 流量限制检查
        if (userInfo.getFlow() <= 0) {
            return UserPermissionResult.error("用户总流量已用完");
        }
        if (userTunnel.getFlow() <= 0) {
            return UserPermissionResult.error("该隧道流量已用完");
        }

        // 删除释放配额，达到上限时仍允许清理。
        if (checkQuota) {
            R quota = checkForwardQuota(currentUser.getUserId(), tunnel.getId().intValue(), userTunnel, userInfo);
            if (quota.getCode() != 0) {
                return UserPermissionResult.error(quota.getMsg());
            }
        }

        return UserPermissionResult.success(userTunnel.getSpeedId(), userTunnel);
    }

    private R checkForwardQuota(Integer userId, Integer tunnelId, UserTunnel userTunnel, User userInfo) {
        // 检查用户总转发数量限制
        long userForwardCount = this.count(new QueryWrapper<Forward>().eq("user_id", userId));
        if (userForwardCount >= userInfo.getNum()) {
            return R.err("用户总转发数量已达上限，当前限制：" + userInfo.getNum() + "个");
        }

        // 检查用户在该隧道的转发数量限制
        QueryWrapper<Forward> tunnelQuery = new QueryWrapper<Forward>()
                .eq("user_id", userId)
                .eq("tunnel_id", tunnelId);

        long tunnelForwardCount = this.count(tunnelQuery);
        if (tunnelForwardCount >= userTunnel.getNum()) {
            return R.err("该隧道转发数量已达上限，当前限制：" + userTunnel.getNum() + "个");
        }

        return R.ok();
    }

    private R checkUserFlowLimits(Integer userId, Tunnel tunnel) {
        User userInfo = userService.getById(userId);
        if (userInfo.getExpTime() != null && userInfo.getExpTime() <= System.currentTimeMillis()) {
            return R.err("当前账号已到期");
        }

        UserTunnel userTunnel = getUserTunnel(userId, tunnel.getId().intValue());
        if (userTunnel == null) {
            return R.err("你没有该隧道权限");
        }

        // 检查隧道权限到期时间
        if (userTunnel.getExpTime() != null && userTunnel.getExpTime() <= System.currentTimeMillis()) {
            return R.err("该隧道权限已到期，无法恢复服务");
        }

        // 检查用户总流量限制
        if (userInfo.getFlow() * BYTES_TO_GB <= userInfo.getInFlow() + userInfo.getOutFlow()) {
            return R.err("用户总流量已用完，无法恢复服务");
        }

        // 检查隧道流量限制
        // 数据库中的流量已按计费类型处理，直接使用总和
        long tunnelFlow = userTunnel.getInFlow() + userTunnel.getOutFlow();

        if (userTunnel.getFlow() * BYTES_TO_GB <= tunnelFlow) {
            return R.err("该隧道流量已用完，无法恢复服务");
        }

        return R.ok();
    }

    private UserTunnel getUserTunnel(Integer userId, Integer tunnelId) {
        return userTunnelService.getOne(new QueryWrapper<UserTunnel>()
                .eq("user_id", userId)
                .eq("tunnel_id", tunnelId));
    }

    private String buildServiceName(Long forwardId, Integer userId, UserTunnel userTunnel) {
        int userTunnelId = (userTunnel != null) ? userTunnel.getId() : 0;
        return forwardId + "_" + userId + "_" + userTunnelId;
    }

    private Map<Long, LinkedHashSet<Integer>> loadBatchAvailablePorts(
            List<Long> nodeIds, Map<Long, Node> nodesById, Set<Long> atomicBatchNodes) {
        Map<Long, Set<Integer>> usedPortsByNode = new HashMap<>();
        for (Long nodeId : nodeIds) {
            usedPortsByNode.put(nodeId, new HashSet<>());
        }

        List<ChainTunnel> usedChainPorts = chainTunnelService.list(
                new QueryWrapper<ChainTunnel>().in("node_id", nodeIds));
        for (ChainTunnel chainTunnel : usedChainPorts) {
            if (chainTunnel.getPort() != null) {
                usedPortsByNode.get(chainTunnel.getNodeId()).add(chainTunnel.getPort());
            }
        }

        List<ForwardPort> usedForwardPorts = forwardPortService.list(
                new QueryWrapper<ForwardPort>().in("node_id", nodeIds));
        for (ForwardPort forwardPort : usedForwardPorts) {
            if (forwardPort.getPort() != null) {
                usedPortsByNode.get(forwardPort.getNodeId()).add(forwardPort.getPort());
            }
        }

        List<Long> onlineNodeIds = nodeIds.stream()
                .filter(nodeId -> Objects.equals(nodesById.get(nodeId).getStatus(), 1))
                .toList();
        Map<Long, GostUtil.ActiveServiceSnapshot> activeServicesByNode = new HashMap<>();
        if (!onlineNodeIds.isEmpty()) {
            int poolSize = Math.min(MAX_PARALLEL_NODE_COMMANDS, onlineNodeIds.size());
            try (ExecutorService executor = Executors.newFixedThreadPool(poolSize)) {
                Map<Long, Future<GostUtil.ActiveServiceSnapshot>> futures = new LinkedHashMap<>();
                for (Long nodeId : onlineNodeIds) {
                    futures.put(nodeId, executor.submit(() -> GostUtil.getActiveServiceSnapshot(nodeId, null)));
                }
                for (Map.Entry<Long, Future<GostUtil.ActiveServiceSnapshot>> entry : futures.entrySet()) {
                    GostUtil.ActiveServiceSnapshot snapshot = entry.getValue().get();
                    activeServicesByNode.put(entry.getKey(), snapshot);
                    if (snapshot.atomicBatchCreate()) {
                        atomicBatchNodes.add(entry.getKey());
                    }
                }
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                throw new IllegalStateException("读取节点监听端口被中断", e);
            } catch (ExecutionException e) {
                Throwable cause = e.getCause() == null ? e : e.getCause();
                throw new IllegalStateException(safeErrorMessage(cause), cause);
            }
        }

        Map<Long, LinkedHashSet<Integer>> availablePortsByNode = new LinkedHashMap<>();
        for (Long nodeId : nodeIds) {
            Node node = nodesById.get(nodeId);
            Set<Integer> usedPorts = usedPortsByNode.get(nodeId);
            GostUtil.ActiveServiceSnapshot snapshot = activeServicesByNode.get(nodeId);
            if (snapshot != null) {
                usedPorts.addAll(snapshot.ports());
            }
            LinkedHashSet<Integer> availablePorts = new LinkedHashSet<>(TunnelServiceImpl.parsePorts(node.getPort()));
            availablePorts.removeAll(usedPorts);
            availablePortsByNode.put(nodeId, availablePorts);
        }
        return availablePortsByNode;
    }

    private PortAllocation allocateBatchPorts(
            Map<Long, LinkedHashSet<Integer>> availablePortsByNode, List<Long> nodeIds, Integer requestedPort) {
        Map<Long, Integer> allocatedPorts = new LinkedHashMap<>();
        if (requestedPort != null) {
            for (Long nodeId : nodeIds) {
                if (!availablePortsByNode.get(nodeId).contains(requestedPort)) {
                    return PortAllocation.failed("指定端口 " + requestedPort + " 不可用（并非所有节点都有此端口）");
                }
            }
            for (Long nodeId : nodeIds) {
                allocatedPorts.put(nodeId, requestedPort);
            }
        } else {
            for (Long nodeId : nodeIds) {
                if (availablePortsByNode.get(nodeId).isEmpty()) {
                    return PortAllocation.failed("暂无可用端口");
                }
            }

            Set<Integer> commonPorts = new HashSet<>(availablePortsByNode.get(nodeIds.getFirst()));
            for (int i = 1; i < nodeIds.size(); i++) {
                commonPorts.retainAll(availablePortsByNode.get(nodeIds.get(i)));
            }
            if (!commonPorts.isEmpty()) {
                Integer port = commonPorts.stream().min(Integer::compareTo).orElseThrow();
                for (Long nodeId : nodeIds) {
                    allocatedPorts.put(nodeId, port);
                }
            } else {
                for (Long nodeId : nodeIds) {
                    allocatedPorts.put(nodeId, availablePortsByNode.get(nodeId).iterator().next());
                }
            }
        }

        for (Map.Entry<Long, Integer> allocation : allocatedPorts.entrySet()) {
            availablePortsByNode.get(allocation.getKey()).remove(allocation.getValue());
        }
        return PortAllocation.success(allocatedPorts);
    }

    private boolean removeBatchRecords(List<Long> forwardIds) {
        if (forwardIds.isEmpty()) {
            return true;
        }
        try {
            Boolean removed = new TransactionTemplate(transactionManager).execute(status -> {
                boolean portsRemoved = forwardPortService.remove(
                        new QueryWrapper<ForwardPort>().in("forward_id", forwardIds));
                boolean forwardsRemoved = this.removeByIds(forwardIds);
                if (!portsRemoved || !forwardsRemoved) {
                    status.setRollbackOnly();
                    return false;
                }
                return true;
            });
            return Boolean.TRUE.equals(removed);
        } catch (RuntimeException e) {
            log.error("批量清理转发记录失败，forwardIds={}", forwardIds, e);
            return false;
        }
    }

    private void retryBatchPlansIndividually(
            List<BatchForwardPlan> plans,
            List<ForwardBatchCreateResultDto> results,
            List<Long> nodeIds,
            Map<Long, Node> nodesById,
            Tunnel tunnel,
            UserTunnel userTunnel,
            Integer limiter) {
        List<IndividualNodeResult> nodeResults;
        try {
            nodeResults = createIndividualServicesInParallel(plans, nodeIds, nodesById, tunnel, userTunnel, limiter);
        } catch (RuntimeException e) {
            boolean cleaned = rollbackBatchServices(plansByNode(plans, nodeIds), userTunnel);
            finishFailedBatch(plans, results, cleaned, "节点逐条创建异常: " + safeErrorMessage(e));
            return;
        }
        Map<BatchForwardPlan, List<IndividualNodeResult>> resultsByPlan = new IdentityHashMap<>();
        for (IndividualNodeResult nodeResult : nodeResults) {
            resultsByPlan.computeIfAbsent(nodeResult.plan(), ignored -> new ArrayList<>()).add(nodeResult);
        }

        List<BatchForwardPlan> successfulPlans = new ArrayList<>();
        for (BatchForwardPlan plan : plans) {
            String serviceName = buildServiceName(plan.forward.getId(), plan.forward.getUserId(), userTunnel);
            ForwardBatchCreateResultDto result = results.get(plan.index);
            result.setForwardName(plan.forward.getName());
            List<IndividualNodeResult> planResults = resultsByPlan.getOrDefault(plan, Collections.emptyList());
            IndividualNodeResult failedResult = planResults.stream()
                    .filter(nodeResult -> !isSuccessfulNodeCommand(nodeResult.response()))
                    .findFirst()
                    .orElse(null);
            if (failedResult == null && planResults.size() == nodeIds.size()) {
                successfulPlans.add(plan);
                continue;
            }

            Map<Long, List<BatchForwardPlan>> attemptedByNode = new LinkedHashMap<>();
            for (Long nodeId : nodeIds) {
                attemptedByNode.put(nodeId, List.of(plan));
            }
            boolean cleaned = rollbackBatchServices(attemptedByNode, userTunnel);
            String failureMessage = failedResult == null
                    ? "部分节点未返回结果"
                    : failedResult.error() != null
                            ? failedResult.error()
                            : failedResult.response() == null || failedResult.response().getMsg() == null
                                    ? "节点无响应"
                                    : failedResult.response().getMsg();
            finishFailedBatch(List.of(plan), results, cleaned, failureMessage);
        }

        if (!activateBatchPlans(successfulPlans)) {
            Map<Long, List<BatchForwardPlan>> attemptedByNode = plansByNode(successfulPlans, nodeIds);
            boolean cleaned = rollbackBatchServices(attemptedByNode, userTunnel);
            finishFailedBatch(successfulPlans, results, cleaned, "节点已响应，但保存启用状态失败");
            return;
        }
        markBatchPlansSuccessful(successfulPlans, results);
    }

    private List<IndividualNodeResult> createIndividualServicesInParallel(
            List<BatchForwardPlan> plans,
            List<Long> nodeIds,
            Map<Long, Node> nodesById,
            Tunnel tunnel,
            UserTunnel userTunnel,
            Integer limiter) {
        int commandCount = plans.size() * nodeIds.size();
        int poolSize = Math.min(MAX_PARALLEL_NODE_COMMANDS, commandCount);
        List<IndividualNodeResult> results = new ArrayList<>(commandCount);
        try (ExecutorService executor = Executors.newFixedThreadPool(Math.max(1, poolSize))) {
            List<Future<IndividualNodeResult>> futures = new ArrayList<>(commandCount);
            for (BatchForwardPlan plan : plans) {
                String serviceName = buildServiceName(plan.forward.getId(), plan.forward.getUserId(), userTunnel);
                for (Long nodeId : nodeIds) {
                    futures.add(executor.submit(() -> {
                        try {
                            GostDto response = GostUtil.AddAndUpdateService(
                                    serviceName, limiter, nodesById.get(nodeId), plan.forward,
                                    plan.forwardPortsByNode.get(nodeId), tunnel, "AddService");
                            return new IndividualNodeResult(plan, nodeId, response, null);
                        } catch (RuntimeException e) {
                            return new IndividualNodeResult(plan, nodeId, null, safeErrorMessage(e));
                        }
                    }));
                }
            }
            for (Future<IndividualNodeResult> future : futures) {
                results.add(future.get());
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException("等待节点逐条创建被中断", e);
        } catch (ExecutionException e) {
            throw new IllegalStateException("节点逐条创建任务失败", e.getCause());
        }
        return results;
    }

    private Map<Long, List<BatchForwardPlan>> plansByNode(List<BatchForwardPlan> plans, List<Long> nodeIds) {
        Map<Long, List<BatchForwardPlan>> plansByNode = new LinkedHashMap<>();
        for (Long nodeId : nodeIds) {
            List<BatchForwardPlan> nodePlans = plans.stream()
                    .filter(plan -> plan.portsByNode.containsKey(nodeId))
                    .toList();
            if (!nodePlans.isEmpty()) {
                plansByNode.put(nodeId, nodePlans);
            }
        }
        return plansByNode;
    }

    private void markBatchPlansFailed(
            List<BatchForwardPlan> plans, List<ForwardBatchCreateResultDto> results, String message) {
        String failureMessage = message == null || message.isBlank() ? "批量创建失败" : message;
        for (BatchForwardPlan plan : plans) {
            ForwardBatchCreateResultDto result = results.get(plan.index);
            result.setSuccess(false);
            result.setMessage(failureMessage);
            result.setForwardName(plan.forward.getName());
        }
    }

    private boolean rollbackBatchServices(
            Map<Long, List<BatchForwardPlan>> attemptedByNode, UserTunnel userTunnel) {
        Map<Long, JSONArray> serviceNamesByNode = new LinkedHashMap<>();
        for (Map.Entry<Long, List<BatchForwardPlan>> entry : attemptedByNode.entrySet()) {
            JSONArray serviceNames = new JSONArray();
            for (BatchForwardPlan plan : entry.getValue()) {
                String prefix = buildServiceName(plan.forward.getId(), plan.forward.getUserId(), userTunnel);
                serviceNames.add(prefix + "_tcp");
                serviceNames.add(prefix + "_udp");
            }
            serviceNamesByNode.put(entry.getKey(), serviceNames);
        }
        return deleteServicesByNode(serviceNamesByNode);
    }

    private boolean deleteServicesByNode(Map<Long, JSONArray> serviceNamesByNode) {
        if (serviceNamesByNode.isEmpty()) {
            return true;
        }
        int poolSize = Math.min(MAX_PARALLEL_NODE_COMMANDS, serviceNamesByNode.size());
        if (poolSize == 1) {
            Map.Entry<Long, JSONArray> entry = serviceNamesByNode.entrySet().iterator().next();
            try {
                return GostUtil.deleteServicesAndVerify(entry.getKey(), entry.getValue());
            } catch (RuntimeException e) {
                log.warn("节点 {} 批量清理任务失败", entry.getKey(), e);
                return false;
            }
        }
        try (ExecutorService executor = Executors.newFixedThreadPool(poolSize)) {
            List<Future<Boolean>> futures = new ArrayList<>(serviceNamesByNode.size());
            for (Map.Entry<Long, JSONArray> entry : serviceNamesByNode.entrySet()) {
                futures.add(executor.submit(() -> GostUtil.deleteServicesAndVerify(entry.getKey(), entry.getValue())));
            }
            boolean deleted = true;
            for (Future<Boolean> future : futures) {
                deleted &= future.get();
            }
            return deleted;
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            log.warn("等待节点批量清理被中断", e);
            return false;
        } catch (ExecutionException e) {
            log.warn("节点批量清理任务失败", e.getCause());
            return false;
        }
    }

    private void finishFailedBatch(
            List<BatchForwardPlan> plans,
            List<ForwardBatchCreateResultDto> results,
            boolean nodeServicesCleaned,
            String message) {
        boolean recordsRemoved = nodeServicesCleaned
                && removeBatchRecords(plans.stream().map(plan -> plan.forward.getId()).toList());
        String failureMessage = message == null || message.isBlank() ? "批量创建失败" : message;
        if (!recordsRemoved) {
            failureMessage += "；节点服务或数据库回滚未能完整确认，已保留端口记录避免再次分配冲突";
        }
        markBatchPlansFailed(plans, results, failureMessage);
    }

    private String safeErrorMessage(Throwable error) {
        String message = error == null ? null : error.getMessage();
        return message == null || message.isBlank() ? "未知错误" : message;
    }

    /**
     * 回滚创建转发过程中已下发成功的节点服务。
     * 每个节点上有 tcp / udp 两条 service，名字前缀相同、后缀不同。
     * 删除失败只记日志，不中断后续回滚。
     */
    private void rollbackCreatedServices(List<JSONObject> success) {
        for (JSONObject jsonObject : success) {
            JSONArray se = new JSONArray();
            se.add(jsonObject.getString("name") + "_tcp");
            se.add(jsonObject.getString("name") + "_udp");
            GostDto deleteService = GostUtil.DeleteService(jsonObject.getLong("node_id"), se);
            if (deleteService == null || !Objects.equals(deleteService.getMsg(), "OK")) {
                log.warn("回滚服务失败: {}", deleteService);
            }
        }
    }


    public List<ChainTunnel> get_port(List<ChainTunnel> chainTunnelList, Integer in_port, Long forward_id) {
        // 防御：隧道没有入口节点（chain_type=1）时，下面 list.getFirst() 会抛 NoSuchElementException，
        // 报错信息无法定位原因。这里提前给出明确错误。
        if (chainTunnelList == null || chainTunnelList.isEmpty()) {
            throw new RuntimeException("该隧道没有入口节点，无法分配端口");
        }
        List<List<Integer>> list = new ArrayList<>();

        // 获取每个节点的端口列表
        for (ChainTunnel tunnel : chainTunnelList) {
            List<Integer> nodePort = getNodePort(tunnel.getNodeId(), forward_id);
            if (nodePort.isEmpty()) {
                throw new RuntimeException("暂无可用端口");
            }
            list.add(nodePort);
        }

        // ========== 如果指定了 in_port，优先检查公有 ==========
        if (in_port != null) {
            for (List<Integer> ports : list) {
                if (!ports.contains(in_port)) {
                    throw new RuntimeException("指定端口 " + in_port + " 不可用（并非所有节点都有此端口）");
                }
            }

            // 所有节点都有该端口 设置回 ChainTunnel
            for (ChainTunnel tunnel : chainTunnelList) {
                tunnel.setPort(in_port);
            }
            return chainTunnelList;
        }

        // ========== 未指定 in_port 查找最小的共同端口 ==========
        Set<Integer> intersection = new HashSet<>(list.getFirst());
        for (int i = 1; i < list.size(); i++) {
            intersection.retainAll(list.get(i));
        }

        if (!intersection.isEmpty()) {
            // 找最小端口
            Integer commonMin = intersection.stream().min(Integer::compareTo).orElseThrow();

            // 设置到所有节点
            for (ChainTunnel tunnel : chainTunnelList) {
                tunnel.setPort(commonMin);
            }

            return chainTunnelList;
        }

        // ========== 没有共同端口取各自第一个可用端口 ==========
        for (int i = 0; i < chainTunnelList.size(); i++) {
            List<Integer> ports = list.get(i);
            Integer first = ports.getFirst();
            chainTunnelList.get(i).setPort(first);
        }

        return chainTunnelList;
    }

    public List<Integer> getNodePort(Long nodeId, Long forward_id) {

        Node node = nodeService.getById(nodeId);
        if (node == null) {
            throw new RuntimeException("节点不存在");
        }

        // 1. 查询隧道转发链占用的端口
        List<ChainTunnel> chainTunnels = chainTunnelService.list(
                new QueryWrapper<ChainTunnel>().eq("node_id", nodeId)
        );
        Set<Integer> usedPorts = chainTunnels.stream()
                .map(ChainTunnel::getPort)
                .filter(Objects::nonNull)
                .collect(Collectors.toSet());


        List<ForwardPort> list = forwardPortService.list(new QueryWrapper<ForwardPort>().eq("node_id", nodeId).ne("forward_id", forward_id));
        Set<Integer> forwardUsedPorts = new HashSet<>();
        for (ForwardPort forwardPort : list) {
            forwardUsedPorts.add(forwardPort.getPort());
        }
        usedPorts.addAll(forwardUsedPorts);
        String ignoredServicePrefix = forward_id == null || forward_id <= 0 ? null : forward_id + "_";
        if (Objects.equals(node.getStatus(), 1)) {
            usedPorts.addAll(GostUtil.getActiveServicePorts(nodeId, ignoredServicePrefix));
        }

        List<Integer> parsedPorts = TunnelServiceImpl.parsePorts(node.getPort());
        return TunnelServiceImpl.filterAvailablePorts(parsedPorts, usedPorts);
    }

    private static class BatchForwardPlan {
        private final int index;
        private final Forward forward;
        private final Map<Long, Integer> portsByNode;
        private final Map<Long, ForwardPort> forwardPortsByNode = new HashMap<>();

        private BatchForwardPlan(int index, Forward forward, Map<Long, Integer> portsByNode) {
            this.index = index;
            this.forward = forward;
            this.portsByNode = portsByNode;
        }
    }

    private record NodeBatchResult(Long nodeId, GostDto response, String error) {}

    private record IndividualNodeResult(
            BatchForwardPlan plan, Long nodeId, GostDto response, String error) {}

    private static class PortAllocation {
        private final Map<Long, Integer> ports;
        private final String error;

        private PortAllocation(Map<Long, Integer> ports, String error) {
            this.ports = ports;
            this.error = error;
        }

        private static PortAllocation success(Map<Long, Integer> ports) {
            return new PortAllocation(ports, null);
        }

        private static PortAllocation failed(String error) {
            return new PortAllocation(Collections.emptyMap(), error);
        }
    }



    // ========== 内部数据类 ==========

    @Data
    private static class UserInfo {
        private final Integer userId;
        private final Integer roleId;
        private final String userName;

        public UserInfo(Integer userId, Integer roleId, String userName) {
            this.userId = userId;
            this.roleId = roleId;
            this.userName = userName;
        }
    }

    @Data
    private static class UserPermissionResult {
        private final boolean hasError;
        private final String errorMessage;
        private final Integer limiter;
        private final UserTunnel userTunnel;

        private UserPermissionResult(boolean hasError, String errorMessage, Integer limiter, UserTunnel userTunnel) {
            this.hasError = hasError;
            this.errorMessage = errorMessage;
            this.limiter = limiter;
            this.userTunnel = userTunnel;
        }

        public static UserPermissionResult success(Integer limiter, UserTunnel userTunnel) {
            return new UserPermissionResult(false, null, limiter, userTunnel);
        }

        public static UserPermissionResult error(String errorMessage) {
            return new UserPermissionResult(true, errorMessage, null, null);
        }
    }


}
