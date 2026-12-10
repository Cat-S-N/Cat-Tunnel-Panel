import { useState, useEffect, useMemo, useRef } from 'react';
import { Button } from "@heroui/button";
import { Card, CardBody, CardHeader } from "@heroui/card";
import { Input } from "@heroui/input";
import { 
  Table, 
  TableHeader, 
  TableColumn, 
  TableBody, 
  TableRow, 
  TableCell 
} from "@heroui/table";
import { 
  Modal, 
  ModalContent, 
  ModalHeader, 
  ModalBody, 
  ModalFooter,
  useDisclosure 
} from "@heroui/modal";
import { Chip } from "@heroui/chip";
import { Select, SelectItem } from "@heroui/select";
import { RadioGroup, Radio } from "@heroui/radio";
import { DatePicker } from "@heroui/date-picker";
import { Spinner } from "@heroui/spinner";
import { Progress } from "@heroui/progress";

import toast from 'react-hot-toast';
import { QuanxPermission, QuanxSubscription } from '@/components/quanx-subscription';
import { SocksNodesSection, SocksNodeItem } from '@/components/socks-nodes-card';
import { SubAccessLogsPanel } from '@/components/sub-access-logs-panel';
import {
  getSubscriptionDiagnosticReasonLabel,
  mergeSubscriptionLineDiagnostics,
  subscriptionLineKey,
} from '@/utils/subscription-line-diagnostics';
import {
  formatPackageExpTime,
  getLinePackageGrantWarning,
  getPackageExpiryMeta,
  getSyncStatusMeta,
} from '@/utils/package-group';
import { UserPackageGroupsModal } from '@/components/package-group/user-package-groups-modal';
import { 
  User, 
  UserForm, 
  UserTunnel, 
  UserTunnelForm, 
  Tunnel, 
  SpeedLimit, 
  Pagination as PaginationType,
  UserPackageBadge,
  UserSubscriptionPackageGroup
} from '@/types';
import {
  getAllUsers,
  createUser,
  updateUser,
  deleteUser,
  getTunnelList,
  assignUserTunnel,
  getUserTunnelList,
  removeUserTunnel,
  updateUserTunnel,
  getSpeedLimitList,
  resetUserFlow,
  getUserLines,
  setLineStatus,
  deleteLine,
  updateLine,
  unassignInboundUser,
  resetSubToken,
  resetSocksPassword,
  getNodeList,
  setUserManagedNodes,
  getUserPackageBadges
} from '@/api';
import { copyTextToClipboard } from '@/utils/clipboard';
import { SubQrToggle } from '@/components/sub-qr';
import { getSubBase } from '@/utils/sub-base';
import { SearchIcon, EditIcon, DeleteIcon, UserIcon, SettingsIcon } from '@/components/icons';
import { parseDate } from "@internationalized/date";


// 工具函数
const formatFlow = (value: number, unit: string = 'bytes'): string => {
  if (unit === 'gb') {
    return `${value} GB`;
  } else {
    if (value === 0) return '0 B';
    if (value < 1024) return `${value} B`;
    if (value < 1024 * 1024) return `${(value / 1024).toFixed(2)} KB`;
    if (value < 1024 * 1024 * 1024) return `${(value / (1024 * 1024)).toFixed(2)} MB`;
    return `${(value / (1024 * 1024 * 1024)).toFixed(2)} GB`;
  }
};

const formatDate = (timestamp?: number | null): string => {
  if (!timestamp || timestamp <= 0) return '永久有效';
  const d = new Date(timestamp);
  if (Number.isNaN(d.getTime())) return '-';
  return d.toLocaleString();
};

const formatLocalIsoDate = (input: Date | number): string => {
  const d = input instanceof Date ? input : new Date(input);
  if (Number.isNaN(d.getTime())) return '';
  const pad = (n: number) => String(n).padStart(2, '0');
  return `${d.getFullYear()}-${pad(d.getMonth() + 1)}-${pad(d.getDate())}`;
};

const formatCompactDateTime = (timestamp?: number): string => {
  if (!timestamp || timestamp <= 0) return '-';
  const d = new Date(timestamp);
  if (Number.isNaN(d.getTime())) return '-';
  const pad = (n: number) => String(n).padStart(2, '0');
  return `${d.getFullYear()}-${pad(d.getMonth() + 1)}-${pad(d.getDate())} ${pad(d.getHours())}:${pad(d.getMinutes())}`;
};

const getExpireStatus = (expTime: number) => {
  const now = Date.now();
  if (expTime < now) {
    return { color: 'danger' as const, text: '已过期' };
  }
  const diffDays = Math.ceil((expTime - now) / (1000 * 60 * 60 * 24));
  if (diffDays <= 7) {
    return { color: 'warning' as const, text: `${diffDays}天后过期` };
  }
  return { color: 'success' as const, text: '正常' };
};

// 获取用户状态（根据status字段）
const getUserStatus = (user: User) => {
  if (user.status === 1) {
    return { color: 'success' as const, text: '正常' };
  } else {
    return { color: 'danger' as const, text: '禁用' };
  }
};

const calculateUserTotalUsedFlow = (user: User): number => {
  return (user.inFlow || 0) + (user.outFlow || 0);
};

const ONE_DAY_MS = 24 * 60 * 60 * 1000;
const SEVEN_DAYS_MS = 7 * ONE_DAY_MS;

const getUserFlowPercent = (user: User): number => {
  if (!user.flow || user.flow <= 0) return 0;
  return (calculateUserTotalUsedFlow(user) / (user.flow * 1024 * 1024 * 1024)) * 100;
};

const isUserExpired = (user: User, now: number): boolean =>
  Boolean(user.expTime && user.expTime > 0 && user.expTime < now);

const isUserExpiringSoon = (user: User, now: number): boolean =>
  Boolean(user.expTime && user.expTime > 0 && user.expTime >= now && user.expTime - now <= SEVEN_DAYS_MS);

const isUserRecentlyCreated = (user: User, now: number): boolean =>
  Boolean(user.createdTime && user.createdTime > 0 && now - user.createdTime <= SEVEN_DAYS_MS);

const isUserCreatedWithin24h = (user: User, now: number): boolean =>
  Boolean(user.createdTime && user.createdTime > 0 && now - user.createdTime <= ONE_DAY_MS);

const isUserFlowWarning = (user: User): boolean =>
  Boolean(user.flow && user.flow > 0 && getUserFlowPercent(user) >= 90);

type UserStatusFilter =
  | 'all'
  | 'active'
  | 'disabled'
  | 'recent'
  | 'expiring_or_expired'
  | 'expiring'
  | 'expired'
  | 'flow_warning';
type UserSortBy = 'default' | 'created_desc' | 'flow_desc' | 'exp_asc';

const calculateTunnelUsedFlow = (tunnel: UserTunnel): number => {
  const inFlow = tunnel.inFlow || 0;
  const outFlow = tunnel.outFlow || 0;
  
  // 后端已按计费类型处理流量，前端直接使用入站+出站总和
  return inFlow + outFlow;
};

export default function UserPage() {
  // 状态管理
  const [users, setUsers] = useState<User[]>([]);
  const [loading, setLoading] = useState(false);
  const [searchKeyword, setSearchKeyword] = useState('');
  const [statusFilter, setStatusFilter] = useState<UserStatusFilter>('all');
  const [sortBy, setSortBy] = useState<UserSortBy>('default');

  const userStats = useMemo(() => {
    const now = Date.now();
    let active = 0;
    let recent = 0;
    let expiring = 0;
    let expired = 0;
    let expiringOrExpired = 0;
    let flowWarning = 0;
    let disabled = 0;
    for (const u of users) {
      const exp = isUserExpired(u, now);
      const expSoon = isUserExpiringSoon(u, now);
      if (u.status !== 1) {
        disabled += 1;
      } else if (!exp) {
        active += 1;
      }
      if (isUserRecentlyCreated(u, now)) recent += 1;
      if (exp) expired += 1;
      if (expSoon) expiring += 1;
      if (exp || expSoon) expiringOrExpired += 1;
      if (isUserFlowWarning(u)) flowWarning += 1;
    }
    return {
      total: users.length,
      active,
      recent,
      expiring,
      expired,
      expiringOrExpired,
      flowWarning,
      disabled,
    };
  }, [users]);

  const displayedUsers = useMemo(() => {
    const now = Date.now();
    const normalizedKeyword = searchKeyword.trim().toLowerCase();
    const filtered = users.filter((u) => {
      if (normalizedKeyword) {
        const usernameMatch = (u.user || '').toLowerCase().includes(normalizedKeyword);
        const nameMatch = (u.name || '').toLowerCase().includes(normalizedKeyword);
        const idMatch = `#${u.id}` === normalizedKeyword || String(u.id) === normalizedKeyword;
        if (!usernameMatch && !nameMatch && !idMatch) {
          return false;
        }
      }
      if (statusFilter === 'active') return u.status === 1 && !isUserExpired(u, now);
      if (statusFilter === 'disabled') return u.status !== 1;
      if (statusFilter === 'recent') return isUserRecentlyCreated(u, now);
      if (statusFilter === 'expiring_or_expired') return isUserExpired(u, now) || isUserExpiringSoon(u, now);
      if (statusFilter === 'expiring') return isUserExpiringSoon(u, now);
      if (statusFilter === 'expired') return isUserExpired(u, now);
      if (statusFilter === 'flow_warning') return isUserFlowWarning(u);
      return true;
    });
    if (sortBy === 'created_desc') {
      return [...filtered].sort((a, b) => {
        const timeDiff = (b.createdTime || 0) - (a.createdTime || 0);
        if (timeDiff !== 0) return timeDiff;
        return (b.id || 0) - (a.id || 0);
      });
    }
    if (sortBy === 'flow_desc') {
      return [...filtered].sort((a, b) => {
        const pctDiff = getUserFlowPercent(b) - getUserFlowPercent(a);
        if (pctDiff !== 0) return pctDiff;
        return calculateUserTotalUsedFlow(b) - calculateUserTotalUsedFlow(a);
      });
    }
    if (sortBy === 'exp_asc') {
      return [...filtered].sort((a, b) => {
        const aExp = a.expTime && a.expTime > 0 ? a.expTime : Number.MAX_SAFE_INTEGER;
        const bExp = b.expTime && b.expTime > 0 ? b.expTime : Number.MAX_SAFE_INTEGER;
        if (aExp !== bExp) return aExp - bExp;
        return (b.id || 0) - (a.id || 0);
      });
    }
    return filtered;
  }, [users, searchKeyword, statusFilter, sortBy]);
  const [pagination, setPagination] = useState<PaginationType>({
    current: 1,
    size: 10,
    total: 0
  });

  // 用户表单相关状态
  const { isOpen: isUserModalOpen, onOpen: onUserModalOpen, onClose: onUserModalClose } = useDisclosure();
  const [isEdit, setIsEdit] = useState(false);
  // 用户表单只管「人」(账号/密码/状态)。
  // 套餐参数(限速、流量、到期、重置日)一律在「分配用户」时按线路填 —— 那才是卖出去的东西。
  // 这里的 num 对协议和中转不生效(转发数量分配路径根本不查);flow(账号总流量)2026-11-17 起
  // 对协议 / 中转也生效 —— 所有线路加起来跑满就全停。给足量默认值(99999 ≈ 不限)、表单里不再让人操心。
  const [userForm, setUserForm] = useState<UserForm>({
    user: '',
    pwd: '',
    status: 1,
    flow: 99999,
    num: 99999,
    expTime: null,
    flowResetTime: 1
  });
  const [userFormLoading, setUserFormLoading] = useState(false);

  // 隧道权限管理相关状态
  const { isOpen: isTunnelModalOpen, onOpen: onTunnelModalOpen, onClose: onTunnelModalClose } = useDisclosure();
  const [currentUser, setCurrentUser] = useState<User | null>(null);
  const [userTunnels, setUserTunnels] = useState<UserTunnel[]>([]);
  const [tunnelListLoading, setTunnelListLoading] = useState(false);  
  
  // 分配新隧道权限相关状态
  const [tunnelForm, setTunnelForm] = useState<UserTunnelForm>({
    tunnelId: null,
    flow: 100,
    num: 10,
    expTime: null,
    flowResetTime: 0,
    speedId: null
  });
  const [assignLoading, setAssignLoading] = useState(false);

  // 编辑隧道权限相关状态
  const { isOpen: isEditTunnelModalOpen, onOpen: onEditTunnelModalOpen, onClose: onEditTunnelModalClose } = useDisclosure();
  const [editTunnelForm, setEditTunnelForm] = useState<UserTunnel | null>(null);
  const [editTunnelLoading, setEditTunnelLoading] = useState(false);

  // 删除确认相关状态
  const { isOpen: isDeleteModalOpen, onOpen: onDeleteModalOpen, onClose: onDeleteModalClose } = useDisclosure();
  const [userToDelete, setUserToDelete] = useState<User | null>(null);
  const [deleteUserLoading, setDeleteUserLoading] = useState(false);

  // 删除隧道权限确认相关状态
  const { isOpen: isDeleteTunnelModalOpen, onOpen: onDeleteTunnelModalOpen, onClose: onDeleteTunnelModalClose } = useDisclosure();
  const [tunnelToDelete, setTunnelToDelete] = useState<UserTunnel | null>(null);
  const [removeTunnelLoading, setRemoveTunnelLoading] = useState(false);
  const loadUsersSeqRef = useRef(0);

  // 重置流量确认相关状态
  const { isOpen: isResetFlowModalOpen, onOpen: onResetFlowModalOpen, onClose: onResetFlowModalClose } = useDisclosure();
  const [userToReset, setUserToReset] = useState<User | null>(null);
  const [resetFlowLoading, setResetFlowLoading] = useState(false);

  // 重置隧道流量确认相关状态
  const { isOpen: isResetTunnelFlowModalOpen, onOpen: onResetTunnelFlowModalOpen, onClose: onResetTunnelFlowModalClose } = useDisclosure();

  // 订阅线路模态框(合体面板:车友的每台机器一条订阅,直连/中转各一条)
  const { isOpen: isSubModalOpen, onOpen: onSubModalOpen, onClose: onSubModalClose } = useDisclosure();
  const [subLines, setSubLines] = useState<any[]>([]);
  const [subLineDiagnostics, setSubLineDiagnostics] = useState<any[] | null>(null);
  const subDiagnosticRows = mergeSubscriptionLineDiagnostics(subLines, subLineDiagnostics);
  const [subSocksNodes, setSubSocksNodes] = useState<SocksNodeItem[]>([]);
  const [subPackageGroups, setSubPackageGroups] = useState<UserSubscriptionPackageGroup[]>([]);
  const [subAllToken, setSubAllToken] = useState<string>('');
  const [subQuantumultXEnabled, setSubQuantumultXEnabled] = useState<boolean>(false);
  const [subUserName, setSubUserName] = useState<string>('');
  // 订阅链接开头:设了「订阅地址(给车友的)」就用它,没设 = 网页地址(和以前一样)。打开弹窗前先取好
  const [subBase, setSubBase] = useState<string>(window.location.origin);

  // 套餐小组联动状态
  const [userPackageBadges, setUserPackageBadges] = useState<Record<string, UserPackageBadge[]>>({});
  const [pkgModalUser, setPkgModalUser] = useState<User | null>(null);

  // 节点管理权限分配模态框（让指定用户管理特定节点）
  const { isOpen: isNodePermOpen, onOpen: onNodePermOpen, onClose: onNodePermClose } = useDisclosure();
  const [nodePermUser, setNodePermUser] = useState<any>(null);
  const [allNodes, setAllNodes] = useState<any[]>([]);
  const [selectedManagedNodeIds, setSelectedManagedNodeIds] = useState<number[]>([]);
  const [nodePermSaving, setNodePermSaving] = useState(false);

  const parseManagedIds = (raw?: string | null): number[] => {
    if (!raw) return [];
    return raw
      .split(',')
      .map((s) => Number(s.trim()))
      .filter((n) => Number.isFinite(n) && n > 0);
  };

  const handleOpenNodePerm = async (user: any) => {
    setNodePermUser(user);
    setSelectedManagedNodeIds(parseManagedIds(user.managedNodes));
    onNodePermOpen();
    try {
      const res = await getNodeList();
      if (res.code === 0) setAllNodes(res.data || []);
    } catch {
      toast.error('加载节点列表失败');
    }
  };

  const handleSaveNodePerm = async () => {
    if (!nodePermUser) return;
    setNodePermSaving(true);
    try {
      const res = await setUserManagedNodes(nodePermUser.id, selectedManagedNodeIds);
      if (res.code === 0) {
        toast.success(
          selectedManagedNodeIds.length > 0
            ? `已授权「${nodePermUser.user}」管理 ${selectedManagedNodeIds.length} 个节点`
            : `已清空「${nodePermUser.user}」的节点管理权限`
        );
        onNodePermClose();
        loadUsers();
      } else {
        toast.error(res.msg || '保存失败');
      }
    } catch {
      toast.error('保存失败');
    } finally {
      setNodePermSaving(false);
    }
  };
  const subUrl = (token: string) => `${subBase}/api/v1/open_api/sub?token=${token}`;
  // Clash / Mihomo 走独立路径:那边吃 YAML,和上面这条 base64 链接列表不通用,
  // 贴错了客户端里是空的。
  const clashUrl = (token: string) => `${subBase}/api/v1/open_api/clash?token=${token}`;

  const handleShowSub = async (user: User) => {
    try {
      const [res, sb] = await Promise.all([getUserLines(user.id), getSubBase()]);
      setSubBase(sb);
      // 后端返回结构从数组改成了 {lines, allSubToken},两种都认(版本不同步也不炸)
      const d: any = res.code === 0 ? res.data : null;
      const lines = Array.isArray(d) ? d : (d?.lines || []);
      const socksNodes: SocksNodeItem[] = !Array.isArray(d) && Array.isArray(d?.socksNodes) ? d.socksNodes : [];
      const packageGroups: UserSubscriptionPackageGroup[] =
        !Array.isArray(d) && Array.isArray(d?.packageGroups) ? d.packageGroups : [];
      setSubAllToken(!Array.isArray(d) && d?.allSubToken ? d.allSubToken : '');
      setSubQuantumultXEnabled(!Array.isArray(d) && d?.quantumultXEnabled === true);
      const diagnostics = !Array.isArray(d) && Array.isArray(d?.lineDiagnostics) ? d.lineDiagnostics : [];
      if (!lines.length && !socksNodes.length && diagnostics.length === 0 && packageGroups.length === 0) {
        toast.error('该车友还没分配任何线路,先去「协议管理」或「中转」分配');
        return;
      }
      setSubUserName(user.user);
      setSubUserId(user.id);
      setSubLines(lines);
      setSubLineDiagnostics(!Array.isArray(d) && Array.isArray(d?.lineDiagnostics) ? d.lineDiagnostics : null);
      setSubSocksNodes(socksNodes);
      setSubPackageGroups(packageGroups);
      onSubModalOpen();
    } catch (e) {
      toast.error('获取订阅失败');
    }
  };
  // 停用/恢复/删除/重置订阅链接之后重新拉一次,让弹窗里的状态与聚合 token 跟着变,不用关掉重开
  const reloadSubLines = async (userId: number) => {
    const res = await getUserLines(userId);
    const d: any = res.code === 0 ? res.data : null;
    setSubLines(Array.isArray(d) ? d : (d?.lines || []));
    setSubLineDiagnostics(!Array.isArray(d) && Array.isArray(d?.lineDiagnostics) ? d.lineDiagnostics : null);
    setSubSocksNodes(!Array.isArray(d) && Array.isArray(d?.socksNodes) ? d.socksNodes : []);
    if (!Array.isArray(d) && d) {
      if (typeof d.allSubToken === 'string') {
        setSubAllToken(d.allSubToken);
      }
      if (typeof d.quantumultXEnabled === 'boolean') {
        setSubQuantumultXEnabled(d.quantumultXEnabled);
      }
      setSubPackageGroups(Array.isArray(d.packageGroups) ? d.packageGroups : []);
    } else {
      setSubPackageGroups([]);
    }
  };
  const [subUserId, setSubUserId] = useState<number | null>(null);

  const [tunnelToReset, setTunnelToReset] = useState<UserTunnel | null>(null);
  const [resetTunnelFlowLoading, setResetTunnelFlowLoading] = useState(false);

  // 其他数据
  const [tunnels, setTunnels] = useState<Tunnel[]>([]);
  const [speedLimits, setSpeedLimits] = useState<SpeedLimit[]>([]);

  // 生命周期
  useEffect(() => {
    loadTunnels();
    loadSpeedLimits();
  }, []);

  useEffect(() => {
    loadUsers();
  }, [pagination.current, pagination.size]);

  const loadUserPackageBadges = async (userIds: number[], seqCheck?: number) => {
    if (userIds.length === 0) {
      setUserPackageBadges({});
      return;
    }
    try {
      const res = await getUserPackageBadges(userIds);
      if (seqCheck !== undefined && seqCheck !== loadUsersSeqRef.current) return;
      if (res.code === 0 && res.data && typeof res.data === 'object') {
        setUserPackageBadges(res.data);
      }
    } catch {
      // 套餐徽章查询失败时静默降级，不阻塞用户列表
    }
  };

  // 数据加载函数
  const loadUsers = async (pageOverride?: number) => {
    const seq = ++loadUsersSeqRef.current;
    setLoading(true);
    try {
      const response = await getAllUsers({
        current: pageOverride ?? pagination.current,
        size: pagination.size,
        keyword: searchKeyword.trim()
      });
      if (seq !== loadUsersSeqRef.current) return;
      
      if (response.code === 0) {
        const rawData: any = response.data;
        const list: User[] = Array.isArray(rawData)
          ? rawData
          : Array.isArray(rawData?.records)
          ? rawData.records
          : [];
        setUsers(list);
        void loadUserPackageBadges(list.map((u) => u.id), seq);
      } else {
        toast.error(response.msg || '获取用户列表失败');
      }
    } catch (error) {
      if (seq === loadUsersSeqRef.current) {
        toast.error('获取用户列表失败');
      }
    } finally {
      if (seq === loadUsersSeqRef.current) {
        setLoading(false);
      }
    }
  };

  const loadTunnels = async () => {
    try {
      const response = await getTunnelList();
      if (response.code === 0) {
        setTunnels(response.data || []);
      }
    } catch (error) {
      console.error('获取隧道列表失败:', error);
    }
  };

  const loadSpeedLimits = async () => {
    try {
      const response = await getSpeedLimitList();
      if (response.code === 0) {
        setSpeedLimits(response.data || []);
      }
    } catch (error) {
      console.error('获取限速规则列表失败:', error);
    }
  };

  const loadUserTunnels = async (userId: number) => {
    setTunnelListLoading(true);
    try {
      const response = await getUserTunnelList({ userId });
      if (response.code === 0) {
        setUserTunnels(response.data || []);
      } else {
        toast.error(response.msg || '获取隧道权限列表失败');
      }
    } catch (error) {
      toast.error('获取隧道权限列表失败');
    } finally {
      setTunnelListLoading(false);
    }
  };

  // 用户管理操作
  const handleSearch = () => {
    if (pagination.current !== 1) {
      setPagination(prev => ({ ...prev, current: 1 }));
    } else {
      loadUsers(1);
    }
  };

  const handleAdd = () => {
    setIsEdit(false);
    setUserForm({
      user: '',
      pwd: '',
      status: 1,
      // 以前默认 100:账号总流量对协议/中转不生效时无所谓,现在会真停 —— 新建的车友默认给足量
      flow: 99999,
      num: 10,
      expTime: null,
      flowResetTime: 0
    });
    onUserModalOpen();
  };

  const handleEdit = (user: User) => {
    setIsEdit(true);
    setUserForm({
      id: user.id,
      name: user.name,
      user: user.user,
      pwd: '',
      status: user.status,
      flow: user.flow,
      num: user.num,
      expTime: user.expTime ? new Date(user.expTime) : null,
      flowResetTime: user.flowResetTime ?? 0
    });
    onUserModalOpen();
  };

  const handleDelete = (user: User) => {
    setUserToDelete(user);
    onDeleteModalOpen();
  };

  const handleConfirmDelete = async () => {
    if (!userToDelete || deleteUserLoading) return;

    setDeleteUserLoading(true);
    try {
      const response = await deleteUser(userToDelete.id);
      if (response.code === 0) {
        toast.success('删除成功');
        loadUsers();
        onDeleteModalClose();
        setUserToDelete(null);
      } else {
        toast.error(response.msg || '删除失败');
      }
    } catch (error) {
      toast.error('删除失败');
    } finally {
      setDeleteUserLoading(false);
    }
  };

  const handleSubmitUser = async () => {
    if (userFormLoading) return;
    if (!userForm.user || (!userForm.pwd && !isEdit)) {
      toast.error('请填写完整信息');
      return;
    }

    setUserFormLoading(true);
    try {
      const submitData: any = {
        ...userForm,
        // 到期留空 = 永不过期。后端约定用 0 表示,别传 null(DTO 上是 @NotNull)
        expTime: userForm.expTime ? userForm.expTime.getTime() : 0
      };

      if (isEdit && !submitData.pwd) {
        delete submitData.pwd;
      }

      const response = isEdit ? await updateUser(submitData) : await createUser(submitData);
      
      if (response.code === 0) {
        toast.success(isEdit ? '更新成功' : '创建成功');
        onUserModalClose();
        loadUsers();
      } else {
        toast.error(response.msg || (isEdit ? '更新失败' : '创建失败'));
      }
    } catch (error) {
      toast.error(isEdit ? '更新失败' : '创建失败');
    } finally {
      setUserFormLoading(false);
    }
  };

  // 隧道权限管理操作
  const handleManageTunnels = (user: User) => {
    setCurrentUser(user);
    setTunnelForm({
      tunnelId: null,
      flow: 100,
      num: 10,
      expTime: null,
      flowResetTime: 0,
      speedId: null
    });
    onTunnelModalOpen();
    loadUserTunnels(user.id);
  };

  const handleAssignTunnel = async () => {
    if (!tunnelForm.tunnelId || !currentUser) {
      toast.error('请填写完整信息');
      return;
    }

    setAssignLoading(true);
    try {
      const response = await assignUserTunnel({
        userId: currentUser.id,
        tunnelId: tunnelForm.tunnelId,
        flow: tunnelForm.flow,
        num: tunnelForm.num,
        // 留空 = 永久,用 0 表示(DTO 上是 @NotNull,不能传 null)
        expTime: tunnelForm.expTime ? tunnelForm.expTime.getTime() : 0,
        flowResetTime: tunnelForm.flowResetTime,
        speedId: tunnelForm.speedId
      });

      if (response.code === 0) {
        toast.success('分配成功');
        setTunnelForm({
          tunnelId: null,
          flow: 100,
          num: 10,
          expTime: null,
          flowResetTime: 0,
          speedId: null
        });
        loadUserTunnels(currentUser.id);
      } else {
        toast.error(response.msg || '分配失败');
      }
    } catch (error) {
      toast.error('分配失败');
    } finally {
      setAssignLoading(false);
    }
  };

  const handleEditTunnel = (userTunnel: UserTunnel) => {
    setEditTunnelForm({
      ...userTunnel,
      expTime: userTunnel.expTime
    });
    onEditTunnelModalOpen();
  };

  const handleUpdateTunnel = async () => {
    if (!editTunnelForm) return;

    setEditTunnelLoading(true);
    try {
      const response = await updateUserTunnel({
        id: editTunnelForm.id,
        flow: editTunnelForm.flow,
        num: editTunnelForm.num,
        expTime: editTunnelForm.expTime,
        flowResetTime: editTunnelForm.flowResetTime,
        speedId: editTunnelForm.speedId,
        status: editTunnelForm.status
      });

      if (response.code === 0) {
        toast.success('更新成功');
        onEditTunnelModalClose();
        if (currentUser) {
          loadUserTunnels(currentUser.id);
        }
      } else {
        toast.error(response.msg || '更新失败');
      }
    } catch (error) {
      toast.error('更新失败');
    } finally {
      setEditTunnelLoading(false);
    }
  };

  const handleRemoveTunnel = (userTunnel: UserTunnel) => {
    setTunnelToDelete(userTunnel);
    onDeleteTunnelModalOpen();
  };

  const handleConfirmRemoveTunnel = async () => {
    if (!tunnelToDelete || removeTunnelLoading) return;

    setRemoveTunnelLoading(true);
    try {
      const response = await removeUserTunnel({ id: tunnelToDelete.id });
      if (response.code === 0) {
        toast.success('删除成功');
        if (currentUser) {
          loadUserTunnels(currentUser.id);
        }
        onDeleteTunnelModalClose();
        setTunnelToDelete(null);
      } else {
        toast.error(response.msg || '删除失败');
      }
    } catch (error) {
      toast.error('删除失败');
    } finally {
      setRemoveTunnelLoading(false);
    }
  };

  // 重置流量相关函数
  const handleResetFlow = (user: User) => {
    setUserToReset(user);
    onResetFlowModalOpen();
  };

  const handleConfirmResetFlow = async () => {
    if (!userToReset) return;

    setResetFlowLoading(true);
    try {
      const response = await resetUserFlow({ 
        id: userToReset.id, 
        type: 1 // 1表示重置用户流量
      });
      
      if (response.code === 0) {
        toast.success('流量重置成功');
        onResetFlowModalClose();
        setUserToReset(null);
        loadUsers(); // 重新加载用户列表
      } else {
        toast.error(response.msg || '重置失败');
      }
    } catch (error) {
      toast.error('重置失败');
    } finally {
      setResetFlowLoading(false);
    }
  };

  // 隧道流量重置相关函数
  const handleResetTunnelFlow = (userTunnel: UserTunnel) => {
    setTunnelToReset(userTunnel);
    onResetTunnelFlowModalOpen();
  };

  const handleConfirmResetTunnelFlow = async () => {
    if (!tunnelToReset) return;

    setResetTunnelFlowLoading(true);
    try {
      const response = await resetUserFlow({ 
        id: tunnelToReset.id, 
        type: 2 // 2表示重置隧道流量
      });
      
      if (response.code === 0) {
        toast.success('隧道流量重置成功');
        onResetTunnelFlowModalClose();
        setTunnelToReset(null);
        if (currentUser) {
          loadUserTunnels(currentUser.id); // 重新加载隧道权限列表
        }
      } else {
        toast.error(response.msg || '重置失败');
      }
    } catch (error) {
      toast.error('重置失败');
    } finally {
      setResetTunnelFlowLoading(false);
    }
  };

  // 过滤数据
  const availableTunnels = tunnels.filter(
    tunnel => !userTunnels.some(ut => ut.tunnelId === tunnel.id)
  );

  const availableSpeedLimits = speedLimits.filter(
    speedLimit => speedLimit.tunnelId === tunnelForm.tunnelId
  );

  const editAvailableSpeedLimits = speedLimits.filter(
    speedLimit => speedLimit.tunnelId === editTunnelForm?.tunnelId
  );

  return (
    
      <div className="px-3 lg:px-6 py-8">
      {/* 页面头部：搜索操作栏 + 快速状态筛选 + 多维排序 */}
      <div className="flex flex-col gap-3 mb-6">
        <div className="flex flex-col sm:flex-row gap-2.5 items-stretch sm:items-center justify-between">
          <div className="flex items-center gap-2 flex-1 max-w-lg">
            <Input
              value={searchKeyword}
              onChange={(e) => setSearchKeyword(e.target.value)}
              placeholder="搜索用户名 / 备注 / #ID（按 / 聚焦）"
              startContent={<SearchIcon className="w-4 h-4 text-default-400 shrink-0" />}
              endContent={
                searchKeyword ? (
                  <button
                    type="button"
                    onClick={() => setSearchKeyword('')}
                    className="text-xs text-default-400 hover:text-foreground px-1 shrink-0"
                    aria-label="清空搜索词"
                  >
                    清空
                  </button>
                ) : undefined
              }
              onKeyDown={(e) => e.key === 'Enter' && handleSearch()}
              className="flex-1"
              classNames={{
                base: "bg-default-100",
                input: "bg-transparent text-sm",
                inputWrapper: "bg-default-100 border-2 border-default-200 hover:border-default-300 focus-within:border-primary data-[hover=true]:border-default-300"
              }}
            />
            <Button
              onPress={handleSearch}
              variant="solid"
              color="primary"
              isIconOnly
              title="刷新并搜索用户列表"
              aria-label="刷新并搜索用户列表"
              className="min-h-10 w-10 shrink-0"
            >
              <SearchIcon className="w-4 h-4" />
            </Button>
          </div>

          <div className="flex items-center justify-between sm:justify-end gap-2">
            {(statusFilter !== 'all' || sortBy !== 'default' || searchKeyword.trim() !== '') && (
              <div className="flex items-center gap-2">
                <span className="text-xs font-mono tabular-nums text-default-500">
                  匹配 {displayedUsers.length}/{userStats.total}
                </span>
                <Button
                  size="sm"
                  variant="light"
                  color="default"
                  className="h-8 min-w-0 px-2 text-xs"
                  onPress={() => {
                    setSearchKeyword('');
                    setStatusFilter('all');
                    setSortBy('default');
                  }}
                >
                  重置
                </Button>
              </div>
            )}
            <Button
              variant="flat"
              color="primary"
              onPress={handleAdd}
              className="shrink-0"
            >
              新增用户
            </Button>
          </div>
        </div>

        <div className="tms-subpanel rounded-md border border-default-200 bg-default-50/70 p-2.5 flex flex-col lg:flex-row lg:items-center justify-between gap-2.5">
          <div className="flex flex-wrap items-center gap-1.5">
            <span className="text-xs text-default-500 mr-0.5 select-none">状态筛选:</span>
            {(
              [
                { key: 'all', label: '全部', count: userStats.total, tone: 'primary' as const },
                { key: 'active', label: '正常', count: userStats.active, tone: 'success' as const },
                { key: 'disabled', label: '禁用', count: userStats.disabled, tone: 'danger' as const },
                { key: 'recent', label: '近7天新注册', count: userStats.recent, tone: 'primary' as const },
                { key: 'expiring_or_expired', label: '即将/已到期', count: userStats.expiringOrExpired, tone: 'warning' as const },
                { key: 'expiring', label: '7天内到期', count: userStats.expiring, tone: 'warning' as const },
                { key: 'expired', label: '已到期', count: userStats.expired, tone: 'danger' as const },
                { key: 'flow_warning', label: '流量预警(≥90%)', count: userStats.flowWarning, tone: 'warning' as const },
              ] as const
            ).map((item) => {
              const active = statusFilter === item.key;
              return (
                <Button
                  key={item.key}
                  size="sm"
                  variant={active ? 'solid' : 'flat'}
                  color={active ? item.tone : 'default'}
                  className="h-7 min-w-0 px-2.5 text-xs font-mono tabular-nums"
                  onPress={() => setStatusFilter(item.key)}
                >
                  {item.label} ({item.count})
                </Button>
              );
            })}
          </div>

          <div className="flex flex-wrap items-center gap-1.5 pt-2 lg:pt-0 border-t lg:border-t-0 border-divider">
            <span className="text-xs text-default-500 mr-0.5 select-none">排序:</span>
            {(
              [
                { key: 'default', label: '默认排序' },
                { key: 'created_desc', label: '最新注册优先' },
                { key: 'flow_desc', label: '流量使用率' },
                { key: 'exp_asc', label: '到期时间' },
              ] as const
            ).map((item) => (
              <Button
                key={item.key}
                size="sm"
                variant={sortBy === item.key ? 'solid' : 'flat'}
                color={sortBy === item.key ? 'secondary' : 'default'}
                className="h-7 min-w-0 px-2.5 text-xs"
                onPress={() => setSortBy(item.key)}
              >
                {item.label}
              </Button>
            ))}
          </div>
        </div>
      </div>

      {/* 用户列表 */}
      {loading ? (
        <div className="flex items-center justify-center h-64">
          <div className="flex items-center gap-3">
            <Spinner size="sm" />
            <span className="text-default-600">正在加载...</span>
          </div>
        </div>
      ) : users.length === 0 ? (
        <Card className="shadow-sm border border-gray-200 dark:border-gray-700">
          <CardBody className="text-center py-16">
            <div className="flex flex-col items-center gap-4">
              <div className="w-16 h-16 bg-default-100 rounded-full flex items-center justify-center">
                <UserIcon className="w-8 h-8 text-default-400" />
              </div>
              <div>
                <h3 className="text-lg font-semibold text-foreground">暂无用户数据</h3>
                <p className="text-default-500 text-sm mt-1">还没有创建任何用户，点击上方按钮开始创建</p>
              </div>
            </div>
          </CardBody>
        </Card>
      ) : displayedUsers.length === 0 ? (
        <Card className="shadow-sm border border-gray-200 dark:border-gray-700">
          <CardBody className="text-center py-14">
            <div className="flex flex-col items-center gap-3">
              <h3 className="text-base font-semibold text-foreground">无匹配用户</h3>
              <p className="text-default-500 text-sm">当前搜索关键字或筛选条件下没有匹配的用户</p>
              <Button
                size="sm"
                color="primary"
                variant="flat"
                onPress={() => {
                  setSearchKeyword('');
                  setStatusFilter('all');
                  setSortBy('default');
                }}
              >
                重置搜索与筛选
              </Button>
            </div>
          </CardBody>
        </Card>
      ) : (
        <div className="grid grid-cols-1 sm:grid-cols-2 lg:grid-cols-3 xl:grid-cols-4 2xl:grid-cols-5 gap-4">
          {displayedUsers.map((user) => {
            const now = Date.now();
            const userStatus = getUserStatus(user);
            const expStatus = user.expTime ? getExpireStatus(user.expTime) : null;
            const usedFlow = calculateUserTotalUsedFlow(user);
            const rawFlowPercent = getUserFlowPercent(user);
            const flowPercent = user.flow > 0 ? Math.min(rawFlowPercent, 100) : 0;
            const isNew24h = isUserCreatedWithin24h(user, now);
            
            return (
              <Card 
                key={user.id} 
                className="shadow-sm border border-divider hover:shadow-md transition-shadow duration-200"
              >
                <CardHeader className="pb-2">
                  <div className="flex justify-between items-start w-full gap-2">
                    <div className="flex-1 min-w-0">
                      <div className="flex items-center gap-1.5 min-w-0">
                        <h3 className="font-semibold text-foreground truncate text-sm">
                          {user.name || user.user}
                        </h3>
                        {isNew24h && (
                          <Chip
                            size="sm"
                            variant="flat"
                            color="primary"
                            className="h-4 px-1 text-[10px] shrink-0"
                          >
                            新注册
                          </Chip>
                        )}
                      </div>
                      <p className="text-xs text-default-500 truncate font-mono">
                        @{user.user} · #{user.id}
                      </p>
                    </div>
                    <div className="flex items-center gap-1 shrink-0">
                      <Chip 
                        color={userStatus.color} 
                        variant="flat" 
                        size="sm"
                        className="text-xs"
                      >
                        {userStatus.text}
                      </Chip>
                    </div>
                  </div>
                </CardHeader>

                <CardBody className="pt-0 pb-3">
                  <div className="space-y-2">
                    {/* 流量信息 */}
                    <div className="space-y-1.5">
                      <div className="flex justify-between text-sm">
                        <span className="text-default-600">账号总流量</span>
                        <span className="font-medium font-mono tabular-nums text-xs">
                          {user.flow > 0 ? formatFlow(user.flow, 'gb') : '不限'}
                        </span>
                      </div>
                      <div className="flex justify-between text-sm">
                        <span className="text-default-600">已使用</span>
                        <span className="font-medium font-mono tabular-nums text-xs text-danger">
                          {formatFlow(usedFlow)}
                          {user.flow > 0 ? ` (${rawFlowPercent.toFixed(1)}%)` : ''}
                        </span>
                      </div>
                      <Progress 
                        size="sm" 
                        value={flowPercent}
                        color={flowPercent >= 90 ? 'danger' : flowPercent > 70 ? 'warning' : 'success'}
                        className="mt-1"
                        aria-label={`流量使用 ${flowPercent.toFixed(1)}%`}
                      />
                    </div>

                    {/* 其他信息 */}
                    <div className="space-y-1.5 pt-2 border-t border-divider">
                      <div className="flex justify-between text-sm">
                        <span className="text-default-600">转发数量</span>
                        <span className="font-medium font-mono tabular-nums text-xs">{user.num}</span>
                      </div>
                      <div className="flex justify-between text-sm">
                        <span className="text-default-600">重置日期</span>
                        <span className="text-xs font-mono tabular-nums">
                          {user.flowResetTime === 0 ? '不重置' : `每月${user.flowResetTime}号`}
                        </span>
                      </div>
                      <div className="flex justify-between text-sm">
                        <span className="text-default-600">注册时间</span>
                        <span className="text-xs font-mono tabular-nums text-default-500">
                          {formatCompactDateTime(user.createdTime)}
                        </span>
                      </div>
                      {/* 用 > 0 而不是直接判真:expTime=0 是「永久」,`0 &&` 会把 0 渲染出来 */}
                      {!!user.expTime && user.expTime > 0 ? (
                        <div className="flex justify-between items-center text-sm">
                          <span className="text-default-600">过期时间</span>
                          <div className="text-right">
                            {expStatus && expStatus.color === 'success' ? (
                              <div className="text-xs font-mono tabular-nums">
                                {formatCompactDateTime(user.expTime)}
                              </div>
                            ) : (
                              <Chip 
                                color={expStatus?.color || 'default'} 
                                variant="flat" 
                                size="sm"
                                className="text-xs"
                              >
                                {expStatus?.text || '未知状态'}
                              </Chip>
                            )}
                          </div>
                        </div>
                      ) : (
                        <div className="flex justify-between text-sm">
                          <span className="text-default-600">过期时间</span>
                          <span className="text-xs font-mono text-default-500">永久有效</span>
                        </div>
                      )}

                      {/* 所属套餐小组徽章 */}
                      {(() => {
                        const pkgBadges = userPackageBadges[String(user.id)] || [];
                        if (pkgBadges.length === 0) return null;
                        return (
                          <div className="pt-1.5 border-t border-divider space-y-1">
                            <div className="text-xs text-default-500">所属套餐</div>
                            <div className="flex flex-wrap gap-1">
                              {pkgBadges.map((b) => {
                                const expMeta = getPackageExpiryMeta(b.expTime, b.status, now, b.groupStatus);
                                const syncMeta = getSyncStatusMeta(b.syncStatus);
                                const chipColor = syncMeta.needsAttention
                                  ? syncMeta.color
                                  : expMeta.isExpired
                                  ? 'danger'
                                  : expMeta.isDisabled
                                  ? 'default'
                                  : expMeta.isExpiringSoon
                                  ? 'warning'
                                  : 'secondary';
                                const suffix = syncMeta.needsAttention
                                  ? ` · ${syncMeta.label}`
                                  : expMeta.isExpired
                                  ? ' · 已到期'
                                  : expMeta.isDisabled
                                  ? ' · 已停用'
                                  : expMeta.isExpiringSoon && expMeta.leftDays != null
                                  ? ` · 剩${expMeta.leftDays}天`
                                  : '';
                                return (
                                  <Chip
                                    key={b.bindingId}
                                    size="sm"
                                    variant="flat"
                                    color={chipColor}
                                    className="h-5 text-[11px] cursor-pointer"
                                    title={`点击管理「${b.groupName}」（到期：${formatPackageExpTime(b.expTime)}，同步：${syncMeta.label}）`}
                                    onClick={() => setPkgModalUser(user)}
                                  >
                                    📦 {b.groupName}{suffix}
                                  </Chip>
                                );
                              })}
                            </div>
                          </div>
                        );
                      })()}
                    </div>
                  </div>
                  
                  <div className="space-y-1.5 mt-3">
                    {/* 第一行：编辑和重置 */}
                    <div className="flex gap-1.5">
                      <Button
                        size="sm"
                        variant="flat"
                        color="primary"
                        onPress={() => handleEdit(user)}
                        className="flex-1 min-h-8"
                        startContent={<EditIcon className="w-3 h-3" />}
                      >
                        编辑
                      </Button>
                      <Button
                        size="sm"
                        variant="flat"
                        color="warning"
                        onPress={() => handleResetFlow(user)}
                        className="flex-1 min-h-8"
                        startContent={
                          <svg className="w-3 h-3" fill="currentColor" viewBox="0 0 20 20">
                            <path fillRule="evenodd" d="M4 2a1 1 0 011 1v2.101a7.002 7.002 0 0111.601 2.566 1 1 0 11-1.885.666A5.002 5.002 0 005.999 7H9a1 1 0 010 2H4a1 1 0 01-1-1V3a1 1 0 011-1zm.008 9.057a1 1 0 011.276.61A5.002 5.002 0 0014.001 13H11a1 1 0 110-2h5a1 1 0 011 1v5a1 1 0 11-2 0v-2.101a7.002 7.002 0 01-11.601-2.566 1 1 0 01.61-1.276z" clipRule="evenodd" />
                          </svg>
                        }
                      >
                        重置
                      </Button>
                    </div>
                    
                    {/* 第二行：权限和删除 */}
                    <div className="flex gap-1.5">
                      <Button
                        size="sm"
                        variant="flat"
                        color="success"
                        onPress={() => handleManageTunnels(user)}
                        className="flex-1 min-h-8"
                        startContent={<SettingsIcon className="w-3 h-3" />}
                      >
                        权限
                      </Button>
                      <Button
                        size="sm"
                        variant="flat"
                        color="danger"
                        onPress={() => handleDelete(user)}
                        className="flex-1 min-h-8"
                        startContent={<DeleteIcon className="w-3 h-3" />}
                      >
                        删除
                      </Button>
                    </div>

                    {/* 第三行:订阅链接 & 套餐 & 节点管理权限 */}
                    <div className="flex gap-1.5">
                      <Button
                        size="sm"
                        variant="flat"
                        color="secondary"
                        onPress={() => handleShowSub(user)}
                        className="flex-1 min-h-8"
                      >
                        🔗 订阅
                      </Button>
                      <Button
                        size="sm"
                        variant="flat"
                        color={(userPackageBadges[String(user.id)]?.length || 0) > 0 ? "primary" : "default"}
                        onPress={() => setPkgModalUser(user)}
                        className="flex-1 min-h-8"
                      >
                        📦 套餐{(userPackageBadges[String(user.id)]?.length || 0) > 0 ? ` (${userPackageBadges[String(user.id)].length})` : ''}
                      </Button>
                      <Button
                        size="sm"
                        variant="flat"
                        color={parseManagedIds((user as any).managedNodes).length > 0 ? "warning" : "default"}
                        onPress={() => handleOpenNodePerm(user)}
                        className="min-h-8 px-2"
                        title="节点管理权限"
                      >
                        🛡️{parseManagedIds((user as any).managedNodes).length > 0 ? ` ${parseManagedIds((user as any).managedNodes).length}` : ''}
                      </Button>
                    </div>
                  </div>
                </CardBody>
              </Card>
            );
          })}
        </div>
      )}


      {/* 用户表单模态框 */}
      <Modal
        isOpen={isUserModalOpen}
        onClose={onUserModalClose}
        size="2xl"
      scrollBehavior="outside"
      backdrop="blur"
      placement="center"
      >
        <ModalContent>
          <ModalHeader>
            {isEdit ? '编辑用户' : '新增用户'}
          </ModalHeader>
          <ModalBody>
            <div className="grid grid-cols-1 md:grid-cols-2 gap-4">
              <Input
                label="用户名"
                value={userForm.user}
                onChange={(e) => setUserForm(prev => ({ ...prev, user: e.target.value }))}
                isRequired
              />
              <Input
                label="密码"
                type="password"
                value={userForm.pwd}
                onChange={(e) => setUserForm(prev => ({ ...prev, pwd: e.target.value }))}
                placeholder={isEdit ? '留空则不修改密码' : '请输入密码'}
                isRequired={!isEdit}
              />
              <DatePicker
                label="账号过期时间(留空=永不过期)"
                value={userForm.expTime && formatLocalIsoDate(userForm.expTime) ? parseDate(formatLocalIsoDate(userForm.expTime)) as any : null}
                onChange={(date) => {
                  if (date) {
                    const jsDate = new Date(date.year, date.month - 1, date.day, 23, 59, 59);
                    setUserForm(prev => ({ ...prev, expTime: jsDate }));
                  } else {
                    setUserForm(prev => ({ ...prev, expTime: null }));
                  }
                }}
                showMonthAndYearPickers
                className="cursor-pointer"
                description="账号总闸:到这天这个人所有线路一起停。单条线路的到期在「分配用户」时单独设"
              />
            </div>

            <div className="text-xs text-default-500 mt-2">
              限速、流量、到期、重置日都在「协议管理 / 中转」的机器卡上点「分配用户」时按线路填,
              那才是真正卖给车友的套餐。这里只管账号本身。
            </div>

            {/* 老的端口/隧道转发业务才用得上的账号级配额,默认折叠,别干扰卖订阅的主流程 */}
            <details className="mt-2">
              <summary className="text-xs text-default-500 cursor-pointer select-none">
                高级(账号总流量 / 端口转发 / 隧道转发)
              </summary>
              <div className="grid grid-cols-1 md:grid-cols-2 gap-4 mt-3">
                <Input
                  label="账号总流量(GB)"
                  type="number"
                  value={userForm.flow.toString()}
                  onChange={(e) => {
                    // 0 = 不限(协议 / 中转按 AccountLimits);以前最小只能填 1
                    const value = Math.min(Math.max(Number(e.target.value) || 0, 0), 99999);
                    setUserForm(prev => ({ ...prev, flow: value }));
                  }}
                  min="0"
                  max="99999"
                  description="0 = 不限。所有线路加起来算,跑满了这个人所有线路一起停(协议/中转也算);老的端口/隧道转发填 0 仍会被停"
                />
                <Input
                  label="转发数量"
                  type="number"
                  value={userForm.num.toString()}
                  onChange={(e) => {
                    const value = Math.min(Math.max(Number(e.target.value) || 0, 1), 99999);
                    setUserForm(prev => ({ ...prev, num: value }));
                  }}
                  min="1"
                  max="99999"
                  description="对协议/中转无效"
                />
                <Select
                  label="流量重置日期"
                  description="每月这天把该用户所有线路的用量清零,跑满被停的线路自动恢复。选「不重置」= 配额是终身的"
                  selectedKeys={[userForm.flowResetTime.toString()]}
                  onSelectionChange={(keys) => {
                    const value = Array.from(keys)[0] as string;
                    setUserForm(prev => ({ ...prev, flowResetTime: Number(value) }));
                  }}
                >
                  <>
                    <SelectItem key="0" textValue="不重置">不重置</SelectItem>
                    {Array.from({ length: 31 }, (_, i) => i + 1).map(day => (
                      <SelectItem key={day.toString()} textValue={`每月${day}号（0点重置）`}>
                        每月{day}号（0点重置）
                      </SelectItem>
                    ))}
                  </>
                </Select>
              </div>
            </details>
            
            <RadioGroup
              label="状态"
              value={userForm.status.toString()}
              onValueChange={(value: string) => setUserForm(prev => ({ ...prev, status: Number(value) }))}
              orientation="horizontal"
            >
              <Radio value="1">正常</Radio>
              <Radio value="0">禁用</Radio>
            </RadioGroup>
          </ModalBody>
          <ModalFooter>
            <Button onPress={onUserModalClose}>
              取消
            </Button>
            <Button
              color="primary"
              onPress={handleSubmitUser}
              isLoading={userFormLoading}
            >
              确定
            </Button>
          </ModalFooter>
        </ModalContent>
      </Modal>

      {/* 隧道权限管理模态框 */}
      <Modal
        isOpen={isTunnelModalOpen}
        onClose={onTunnelModalClose}
        size="2xl"
      scrollBehavior="outside"
      backdrop="blur"
      placement="center"
        isDismissable={false}
        classNames={{
          base: "max-w-[95vw] sm:max-w-4xl"
        }}
      >
        <ModalContent>
          <ModalHeader>
            用户 {currentUser?.user} 的隧道权限管理
          </ModalHeader>
          <ModalBody>
            <div className="space-y-6">
              {/* 分配新权限部分 */}
              <div>
                <h3 className="text-lg font-semibold mb-4">分配新权限</h3>
                <div className="space-y-4">
                  <div className="grid grid-cols-1 md:grid-cols-2 gap-4">
                    <Select
                      label="选择隧道"
                      selectedKeys={tunnelForm.tunnelId ? [tunnelForm.tunnelId.toString()] : []}
                      onSelectionChange={(keys) => {
                        const value = Array.from(keys)[0] as string;
                        setTunnelForm(prev => ({ ...prev, tunnelId: Number(value) || null, speedId: null }));
                      }}
                    >
                      {availableTunnels.map(tunnel => (
                        <SelectItem key={tunnel.id.toString()} textValue={tunnel.name}>
                          {tunnel.name}
                        </SelectItem>
                      ))}
                    </Select>
                    
                    <Select
                      label="限速规则"
                      selectedKeys={tunnelForm.speedId ? [tunnelForm.speedId.toString()] : ["null"]}
                      onSelectionChange={(keys) => {
                        const value = Array.from(keys)[0] as string;
                        setTunnelForm(prev => ({ ...prev, speedId: value === "null" ? null : Number(value) }));
                      }}
                      isDisabled={!tunnelForm.tunnelId}
                    >
                      {[
                        <SelectItem key="null" textValue="不限速">不限速</SelectItem>,
                        ...availableSpeedLimits.map(speedLimit => (
                          <SelectItem key={speedLimit.id.toString()} textValue={speedLimit.name}>
                            {speedLimit.name}
                          </SelectItem>
                        ))
                      ]}
                    </Select>
                    
                    <Input
                      label="流量限制(GB)"
                      type="number"
                      value={tunnelForm.flow.toString()}
                      onChange={(e) => {
                        const value = Math.min(Math.max(Number(e.target.value) || 0, 1), 99999);
                        setTunnelForm(prev => ({ ...prev, flow: value }));
                      }}
                      min="1"
                      max="99999"
                    />
                    
                    <Input
                      label="转发数量"
                      type="number"
                      value={tunnelForm.num.toString()}
                      onChange={(e) => {
                        const value = Math.min(Math.max(Number(e.target.value) || 0, 1), 99999);
                        setTunnelForm(prev => ({ ...prev, num: value }));
                      }}
                      min="1"
                      max="99999"
                    />
                    
                    <Select
                      label="流量重置日期"
                      selectedKeys={[tunnelForm.flowResetTime.toString()]}
                      onSelectionChange={(keys) => {
                        const value = Array.from(keys)[0] as string;
                        setTunnelForm(prev => ({ ...prev, flowResetTime: Number(value) }));
                      }}
                    >
                      <>
                        <SelectItem key="0" textValue="不重置">
                          不重置
                        </SelectItem>
                      {Array.from({ length: 31 }, (_, i) => i + 1).map(day => (
                        <SelectItem key={day.toString()} textValue={`每月${day}号（0点重置）`}>
                          每月{day}号（0点重置）
                        </SelectItem>
                      ))}
                      </>
                    </Select>
                    
                    <DatePicker
                      label="到期时间(留空=永久)"
                      value={tunnelForm.expTime && formatLocalIsoDate(tunnelForm.expTime) ? parseDate(formatLocalIsoDate(tunnelForm.expTime)) as any : null}
                      onChange={(date) => {
                        if (date) {
                          const jsDate = new Date(date.year, date.month - 1, date.day, 23, 59, 59);
                          setTunnelForm(prev => ({ ...prev, expTime: jsDate }));
                        } else {
                          setTunnelForm(prev => ({ ...prev, expTime: null }));
                        }
                      }}
                      showMonthAndYearPickers
                      className="cursor-pointer"
                    />
                  </div>
                  
                  <Button
                    color="primary"
                    onPress={handleAssignTunnel}
                    isLoading={assignLoading}
                  >
                    分配权限
                  </Button>
                </div>
              </div>

              {/* 已有权限部分 */}
              <div>
                <h3 className="text-lg font-semibold mb-4">已有权限</h3>
                <Table
                  aria-label="用户隧道权限列表"
                  classNames={{
                    wrapper: "shadow-none",
                    th: "bg-gray-50 dark:bg-gray-800 text-gray-700 dark:text-gray-300 font-medium"
                  }}
                >
                  <TableHeader>
                    <TableColumn>隧道名称</TableColumn>
                    <TableColumn>流量统计</TableColumn>
                    <TableColumn>转发数量</TableColumn>
                    <TableColumn>状态</TableColumn>
                    <TableColumn>限速规则</TableColumn>
                    <TableColumn>重置时间</TableColumn>
                    <TableColumn>到期时间</TableColumn>
                    <TableColumn>操作</TableColumn>
                  </TableHeader>
                  <TableBody
                    items={userTunnels}
                    isLoading={tunnelListLoading}
                    loadingContent={<Spinner />}
                    emptyContent="暂无隧道权限"
                  >
                    {(userTunnel) => (
                      <TableRow key={userTunnel.id}>
                        <TableCell>{userTunnel.tunnelName}</TableCell>
                        <TableCell>
                          <div className="flex flex-col gap-1">
                            <div className="flex justify-between text-small">
                              <span className="text-gray-600">限制:</span>
                              <span className="font-medium">{formatFlow(userTunnel.flow, 'gb')}</span>
                            </div>
                            <div className="flex justify-between text-small">
                              <span className="text-gray-600">已用:</span>
                              <span className="font-medium text-danger">
                                {formatFlow(calculateTunnelUsedFlow(userTunnel))}
                              </span>
                            </div>
                          </div>
                        </TableCell>
                        <TableCell>{userTunnel.num}</TableCell>
                        <TableCell>
                          <Chip
                            color={userTunnel.status === 1 ? 'success' : 'danger'}
                            size="sm"
                            variant="flat"
                          >
                            {userTunnel.status === 1 ? '正常' : '禁用'}
                          </Chip>
                        </TableCell>
                        <TableCell>
                          <Chip
                            color={userTunnel.speedLimitName ? 'warning' : 'success'}
                            size="sm"
                            variant="flat"
                          >
                            {userTunnel.speedLimitName || '不限速'}
                          </Chip>
                        </TableCell>
                        <TableCell>{userTunnel.flowResetTime === 0 ? '不重置' : `每月${userTunnel.flowResetTime}号`}</TableCell>
                        <TableCell>{formatDate(userTunnel.expTime)}</TableCell>
                        <TableCell>
                          <div className="flex items-center gap-2">
                            <Button
                              size="sm"
                              variant="flat"
                              color="primary"
                              isIconOnly
                              onClick={() => handleEditTunnel(userTunnel)}
                            >
                              <EditIcon className="w-4 h-4" />
                            </Button>
                            <Button
                              size="sm"
                              variant="flat"
                              color="warning"
                              isIconOnly
                              onClick={() => handleResetTunnelFlow(userTunnel)}
                              title="重置流量"
                            >
                              <svg className="w-4 h-4" fill="currentColor" viewBox="0 0 20 20">
                                <path fillRule="evenodd" d="M4 2a1 1 0 011 1v2.101a7.002 7.002 0 0111.601 2.566 1 1 0 11-1.885.666A5.002 5.002 0 005.999 7H9a1 1 0 010 2H4a1 1 0 01-1-1V3a1 1 0 011-1zm.008 9.057a1 1 0 011.276.61A5.002 5.002 0 0014.001 13H11a1 1 0 110-2h5a1 1 0 011 1v5a1 1 0 11-2 0v-2.101a7.002 7.002 0 01-11.601-2.566 1 1 0 01.61-1.276z" clipRule="evenodd" />
                              </svg>
                            </Button>
                            <Button
                              size="sm"
                              variant="flat"
                              color="danger"
                              isIconOnly
                              onClick={() => handleRemoveTunnel(userTunnel)}
                            >
                              <DeleteIcon className="w-4 h-4" />
                            </Button>
                          </div>
                        </TableCell>
                      </TableRow>
                    )}
                  </TableBody>
                </Table>
              </div>
            </div>
          </ModalBody>
          <ModalFooter>
            <Button onPress={onTunnelModalClose}>
              关闭
            </Button>
          </ModalFooter>
        </ModalContent>
      </Modal>

      {/* 编辑隧道权限模态框 */}
      <Modal
        isOpen={isEditTunnelModalOpen}
        onClose={onEditTunnelModalClose}
        size="2xl"
      scrollBehavior="outside"
      backdrop="blur"
      placement="center"
        isDismissable={false}
      >
        <ModalContent>
          <ModalHeader>
            编辑隧道权限 - {editTunnelForm?.tunnelName}
          </ModalHeader>
          <ModalBody>
            {editTunnelForm && (
              <>
                <div className="grid grid-cols-1 md:grid-cols-2 gap-4">
                  <Input
                    label="流量限制(GB)"
                    type="number"
                    value={editTunnelForm.flow.toString()}
                    onChange={(e) => {
                      const value = Math.min(Math.max(Number(e.target.value) || 0, 1), 99999);
                      setEditTunnelForm(prev => prev ? { ...prev, flow: value } : null);
                    }}
                    min="1"
                    max="99999"
                  />
                  
                  <Input
                    label="转发数量"
                    type="number"
                    value={editTunnelForm.num.toString()}
                    onChange={(e) => {
                      const value = Math.min(Math.max(Number(e.target.value) || 0, 1), 99999);
                      setEditTunnelForm(prev => prev ? { ...prev, num: value } : null);
                    }}
                    min="1"
                    max="99999"
                  />
                  
                  <Select
                    label="限速规则"
                    selectedKeys={editTunnelForm.speedId ? [editTunnelForm.speedId.toString()] : ['null']}
                    onSelectionChange={(keys) => {
                      const value = Array.from(keys)[0] as string;
                      setEditTunnelForm(prev => prev ? { ...prev, speedId: value === 'null' ? null : Number(value) } : null);
                    }}
                  >
                    {[
                      <SelectItem key="null" textValue="不限速">不限速</SelectItem>,
                      ...editAvailableSpeedLimits.map(speedLimit => (
                        <SelectItem key={speedLimit.id.toString()} textValue={speedLimit.name}>
                          {speedLimit.name}
                        </SelectItem>
                      ))
                    ]}
                  </Select>
                  
                  <Select
                    label="流量重置日期"
                    selectedKeys={[editTunnelForm.flowResetTime.toString()]}
                    onSelectionChange={(keys) => {
                      const value = Array.from(keys)[0] as string;
                      setEditTunnelForm(prev => prev ? { ...prev, flowResetTime: Number(value) } : null);
                    }}
                  >
                    <>
                      <SelectItem key="0" textValue="不重置">
                        不重置
                      </SelectItem>
                    {Array.from({ length: 31 }, (_, i) => i + 1).map(day => (
                      <SelectItem key={day.toString()} textValue={`每月${day}号（0点重置）`}>
                        每月{day}号（0点重置）
                      </SelectItem>
                    ))}
                    </>
                  </Select>
                  
                  <DatePicker
                    label="到期时间(留空=永久)"
                    value={editTunnelForm.expTime && editTunnelForm.expTime > 0 && formatLocalIsoDate(editTunnelForm.expTime) ? parseDate(formatLocalIsoDate(editTunnelForm.expTime)) as any : null}
                    onChange={(date) => {
                      if (date) {
                        const jsDate = new Date(date.year, date.month - 1, date.day, 23, 59, 59);
                        setEditTunnelForm(prev => prev ? { ...prev, expTime: jsDate.getTime() } : null);
                      } else {
                        // 清空 = 永久(0)。之前这里给的是 Date.now(),等于一清空权限立刻过期,行为反了
                        setEditTunnelForm(prev => prev ? { ...prev, expTime: 0 } : null);
                      }
                    }}
                    showMonthAndYearPickers
                    className="cursor-pointer"
                  />
                </div>
                
                <RadioGroup
                  label="状态"
                  value={editTunnelForm.status.toString()}
                  onValueChange={(value: string) => setEditTunnelForm(prev => prev ? { ...prev, status: Number(value) } : null)}
                  orientation="horizontal"
                >
                  <Radio value="1">正常</Radio>
                  <Radio value="0">禁用</Radio>
                </RadioGroup>
              </>
            )}
          </ModalBody>
          <ModalFooter>
            <Button onPress={onEditTunnelModalClose}>
              取消
            </Button>
            <Button
              color="primary"
              onPress={handleUpdateTunnel}
              isLoading={editTunnelLoading}
            >
              确定
            </Button>
          </ModalFooter>
        </ModalContent>
      </Modal>

      {/* 删除确认对话框 */}
      <Modal
        isOpen={isDeleteModalOpen}
        onClose={onDeleteModalClose}
        size="2xl"
      scrollBehavior="outside"
      backdrop="blur"
      placement="center"
      >
        <ModalContent>
          <ModalHeader className="flex flex-col gap-1">
            确认删除用户
          </ModalHeader>
          <ModalBody>
            <div className="flex items-center gap-4">
              <div className="w-12 h-12 bg-danger-100 rounded-full flex items-center justify-center">
                <DeleteIcon className="w-6 h-6 text-danger" />
              </div>
              <div className="flex-1">
                <p className="text-foreground">
                  确定要删除用户 <span className="font-semibold text-danger">&quot;{userToDelete?.user}&quot;</span> 吗？
                </p>
                <p className="text-small text-default-500 mt-1">
                  此操作不可撤销，用户的所有数据将被永久删除。
                </p>
              </div>
            </div>
          </ModalBody>
          <ModalFooter>
            <Button 
              variant="light" 
              onPress={onDeleteModalClose}
            >
              取消
            </Button>
            <Button 
              color="danger" 
              onPress={handleConfirmDelete}
              isLoading={deleteUserLoading}
            >
              确认删除
            </Button>
          </ModalFooter>
        </ModalContent>
      </Modal>

      {/* 删除隧道权限确认对话框 */}
      <Modal
        isOpen={isDeleteTunnelModalOpen}
        onClose={onDeleteTunnelModalClose}
        size="2xl"
      scrollBehavior="outside"
      backdrop="blur"
      placement="center"
      >
        <ModalContent>
          <ModalHeader className="flex flex-col gap-1">
            确认删除隧道权限
          </ModalHeader>
          <ModalBody>
            <div className="flex items-center gap-4">
              <div className="w-12 h-12 bg-danger-100 rounded-full flex items-center justify-center">
                <DeleteIcon className="w-6 h-6 text-danger" />
              </div>
              <div className="flex-1">
                <p className="text-foreground">
                  确定要删除用户 <span className="font-semibold">{currentUser?.user}</span> 对隧道 <span className="font-semibold text-danger">&quot;{tunnelToDelete?.tunnelName}&quot;</span> 的权限吗？
                </p>
                <p className="text-small text-default-500 mt-1">
                  删除后该用户将无法使用此隧道创建转发，此操作不可撤销。
                </p>
              </div>
            </div>
          </ModalBody>
          <ModalFooter>
            <Button 
              variant="light" 
              onPress={onDeleteTunnelModalClose}
            >
              取消
            </Button>
            <Button 
              color="danger" 
              onPress={handleConfirmRemoveTunnel}
              isLoading={removeTunnelLoading}
            >
              确认删除
            </Button>
          </ModalFooter>
        </ModalContent>
      </Modal>

      {/* 重置流量确认对话框 */}
      <Modal
        isOpen={isResetFlowModalOpen}
        onClose={onResetFlowModalClose}
        size="2xl"
      scrollBehavior="outside"
      backdrop="blur"
      placement="center"
      >
        <ModalContent>
          <ModalHeader className="flex flex-col gap-1">
            确认重置流量
          </ModalHeader>
          <ModalBody>
            <div className="flex items-center gap-4">
              <div className="w-12 h-12 bg-warning-100 rounded-full flex items-center justify-center">
                <svg className="w-6 h-6 text-warning" fill="currentColor" viewBox="0 0 20 20">
                  <path fillRule="evenodd" d="M4 2a1 1 0 011 1v2.101a7.002 7.002 0 0111.601 2.566 1 1 0 11-1.885.666A5.002 5.002 0 005.999 7H9a1 1 0 010 2H4a1 1 0 01-1-1V3a1 1 0 011-1zm.008 9.057a1 1 0 011.276.61A5.002 5.002 0 0014.001 13H11a1 1 0 110-2h5a1 1 0 011 1v5a1 1 0 11-2 0v-2.101a7.002 7.002 0 01-11.601-2.566 1 1 0 01.61-1.276z" clipRule="evenodd" />
                </svg>
              </div>
              <div className="flex-1">
                <p className="text-foreground">
                  确定要重置用户 <span className="font-semibold text-warning">&quot;{userToReset?.user}&quot;</span> 的流量吗？
                </p>
                <p className="text-small text-default-500 mt-1">
                  该操作只会重置账号流量不会重置隧道权限流量，重置后该用户的上下行流量将归零，此操作不可撤销。
                </p>
                <div className="tms-inline-alert-warning mt-2 p-2 bg-warning-50 dark:bg-warning-100/10 rounded text-xs">
                  <div className="text-warning-700 dark:text-warning-300">
                    当前流量使用情况：
                  </div>
                  <div className="mt-1 space-y-1">
                    <div className="flex justify-between">
                      <span>上行流量：</span>
                      <span className="font-mono">{userToReset ? formatFlow(userToReset.inFlow || 0) : '-'}</span>
                    </div>
                    <div className="flex justify-between">
                      <span>下行流量：</span>
                      <span className="font-mono">{userToReset ? formatFlow(userToReset.outFlow || 0) : '-'}</span>
                    </div>
                    <div className="flex justify-between font-medium">
                      <span>总计：</span>
                      <span className="font-mono text-warning-700 dark:text-warning-300">
                        {userToReset ? formatFlow(calculateUserTotalUsedFlow(userToReset)) : '-'}
                      </span>
                    </div>
                  </div>
                </div>
              </div>
            </div>
          </ModalBody>
          <ModalFooter>
            <Button 
              variant="light" 
              onPress={onResetFlowModalClose}
            >
              取消
            </Button>
            <Button 
              color="warning" 
              onPress={handleConfirmResetFlow}
              isLoading={resetFlowLoading}
            >
              确认重置
            </Button>
          </ModalFooter>
        </ModalContent>
      </Modal>

      {/* 重置隧道流量确认对话框 */}
      <Modal
        isOpen={isResetTunnelFlowModalOpen}
        onClose={onResetTunnelFlowModalClose}
        size="2xl"
      scrollBehavior="outside"
      backdrop="blur"
      placement="center"
      >
        <ModalContent>
          <ModalHeader className="flex flex-col gap-1">
            确认重置隧道流量
          </ModalHeader>
          <ModalBody>
            <div className="flex items-center gap-4">
              <div className="w-12 h-12 bg-warning-100 rounded-full flex items-center justify-center">
                <svg className="w-6 h-6 text-warning" fill="currentColor" viewBox="0 0 20 20">
                  <path fillRule="evenodd" d="M4 2a1 1 0 011 1v2.101a7.002 7.002 0 0111.601 2.566 1 1 0 11-1.885.666A5.002 5.002 0 005.999 7H9a1 1 0 010 2H4a1 1 0 01-1-1V3a1 1 0 011-1zm.008 9.057a1 1 0 011.276.61A5.002 5.002 0 0014.001 13H11a1 1 0 110-2h5a1 1 0 011 1v5a1 1 0 11-2 0v-2.101a7.002 7.002 0 01-11.601-2.566 1 1 0 01.61-1.276z" clipRule="evenodd" />
                </svg>
              </div>
              <div className="flex-1">
                <p className="text-foreground">
                  确定要重置用户 <span className="font-semibold">{currentUser?.user}</span> 对隧道 <span className="font-semibold text-warning">&quot;{tunnelToReset?.tunnelName}&quot;</span> 的流量吗？
                </p>
                <p className="text-small text-default-500 mt-1">
                  该操作只会重置隧道权限流量不会重置账号流量，重置后该隧道权限的上下行流量将归零，此操作不可撤销。
                </p>
                <div className="tms-inline-alert-warning mt-2 p-2 bg-warning-50 dark:bg-warning-100/10 rounded text-xs">
                  <div className="text-warning-700 dark:text-warning-300">
                    当前流量使用情况：
                  </div>
                  <div className="mt-1 space-y-1">
                    <div className="flex justify-between">
                      <span>上行流量：</span>
                      <span className="font-mono">{tunnelToReset ? formatFlow(tunnelToReset.inFlow || 0) : '-'}</span>
                    </div>
                    <div className="flex justify-between">
                      <span>下行流量：</span>
                      <span className="font-mono">{tunnelToReset ? formatFlow(tunnelToReset.outFlow || 0) : '-'}</span>
                    </div>
                    <div className="flex justify-between font-medium">
                      <span>总计：</span>
                      <span className="font-mono text-warning-700 dark:text-warning-300">
                        {tunnelToReset ? formatFlow(calculateTunnelUsedFlow(tunnelToReset)) : '-'}
                      </span>
                    </div>
                  </div>
                </div>
              </div>
            </div>
          </ModalBody>
          <ModalFooter>
            <Button 
              variant="light" 
              onPress={onResetTunnelFlowModalClose}
            >
              取消
            </Button>
            <Button 
              color="warning" 
              onPress={handleConfirmResetTunnelFlow}
              isLoading={resetTunnelFlowLoading}
            >
              确认重置
            </Button>
          </ModalFooter>
        </ModalContent>
      </Modal>

      {/* 订阅线路(合体面板:车友的每台机器一条订阅,直连/中转各一条) */}
      <Modal isOpen={isSubModalOpen} onClose={onSubModalClose} size="2xl" scrollBehavior="inside" backdrop="blur" placement="center">
        <ModalContent>
          <ModalHeader>🔗 {subUserName} 的订阅线路({subLines.length})</ModalHeader>
          <ModalBody className="space-y-3">
            {subUserId != null && (
              <QuanxPermission
                userId={subUserId}
                enabled={subQuantumultXEnabled}
                onChange={setSubQuantumultXEnabled}
              />
            )}
            <div className="text-small text-default-500">
              每台机器一条订阅(直连 / 中转各一条)。发对应的一条给车友:v2rayN → 订阅 → 添加 → 粘贴 → 更新。
            </div>

            {subPackageGroups.length > 0 && (
              <div className="tms-subpanel rounded-lg border border-secondary/30 bg-secondary/5 p-3 space-y-2">
                <div className="text-xs font-semibold text-secondary">📦 已绑定套餐 ({subPackageGroups.length})</div>
                <div className="flex flex-wrap gap-1.5">
                  {subPackageGroups.map((pg) => {
                    const expMeta = getPackageExpiryMeta(pg.expTime, pg.status);
                    const syncMeta = getSyncStatusMeta(pg.syncStatus);
                    return (
                      <Chip
                        key={pg.bindingId}
                        size="sm"
                        variant="flat"
                        color={syncMeta.needsAttention ? syncMeta.color : expMeta.color}
                        title={pg.syncError || undefined}
                      >
                        {pg.groupName} · {expMeta.label}
                        {pg.expTime && pg.expTime > 0 ? ` (${formatPackageExpTime(pg.expTime)})` : ''}
                        {syncMeta.needsAttention ? ` · ${syncMeta.label}` : ''}
                      </Chip>
                    );
                  })}
                </div>
              </div>
            )}

            {subAllToken && subLines.length >= 1 && (
              <div className="tms-subpanel-featured border border-primary/40 bg-primary/5 rounded-lg p-3 space-y-2">
                <div className="flex items-center gap-2 flex-wrap">
                  <Chip size="sm" color="primary" variant="flat">⭐ 全部线路</Chip>
                  <span className="text-sm">一条链接包含他所有线路,推荐发这条</span>
                  <Chip size="sm" variant="flat">
                    {subLines.reduce((n: number, l: any) => n + (l.protocolCount || 0), 0)} 协议
                  </Chip>
                </div>
                <Input
                  readOnly
                  size="sm"
                  value={subUrl(subAllToken)}
                  onClick={(e: any) => { if (e.target?.select) e.target.select(); }}
                />
                <div className="flex gap-2 items-start">
                  <Button
                    size="sm"
                    color="primary"
                    onPress={async () => {
                      (await copyTextToClipboard(subUrl(subAllToken)))
                        ? toast.success('已复制聚合订阅')
                        : toast.error('复制失败,点框内已全选,按 Ctrl+C');
                    }}
                  >
                    复制这条
                  </Button>
                  <SubQrToggle url={subUrl(subAllToken)} />
                  <Button
                    size="sm"
                    variant="flat"
                    onPress={async () => {
                      (await copyTextToClipboard(clashUrl(subAllToken)))
                        ? toast.success('已复制 Clash / Mihomo 订阅')
                        : toast.error('复制失败');
                    }}
                  >
                    复制 Clash 版
                  </Button>
                  <Button
                    size="sm"
                    color="warning"
                    variant="flat"
                    className="ml-auto"
                    onPress={async () => {
                      if (subUserId == null) return;
                      if (!confirm('确定重置该用户的「全部线路」聚合订阅链接？\n旧链接将立刻失效，需把新链接发给用户重新导入。')) return;
                      const res = await resetSubToken({ userId: subUserId, resetAll: true });
                      if (res.code === 0) {
                        toast.success('已重置聚合订阅链接');
                        await reloadSubLines(subUserId);
                      } else {
                        toast.error(res.msg || '重置失败');
                      }
                    }}
                  >
                    重置链接
                  </Button>
                </div>
                {subQuantumultXEnabled && <QuanxSubscription base={subBase} token={subAllToken} />}
                <div className="text-tiny text-default-400">
                  节点名自带线路标识。以后给他新开线路不用再发链接,他更新订阅就有了。
                  线路到期或跑满流量会自动从这条订阅里消失。
                </div>
              </div>
            )}
            {subDiagnosticRows.map((ln: any, idx: number) => {
              const legacyLine = subLines.find((line: any) => subscriptionLineKey(line) === subscriptionLineKey(ln));
              const diagnostic = ln.diagnosticAvailable ? ln : null;
              const grantedPackages: string[] = Array.isArray(legacyLine?.grantedByPackages)
                ? legacyLine.grantedByPackages
                : Array.isArray(ln.grantedByPackages)
                ? ln.grantedByPackages
                : [];
              const hasManualGrant = Boolean(legacyLine?.hasManualGrant ?? ln.hasManualGrant);
              const packageBlockedReason = diagnostic?.packageBlockedReason ?? legacyLine?.packageBlockedReason ?? ln.packageBlockedReason ?? null;
              if (!legacyLine) return <div key={`diagnostic-${subscriptionLineKey(ln)}`} className="rounded-xl border border-default-200 p-3 text-sm space-y-1.5" role="status">
                <div className="flex items-center gap-1.5 flex-wrap">
                  <div className="font-semibold">{ln.nodeName}{ln.landingName ? ` → ${ln.landingName}` : ''} · {ln.includedByAggregate ? '满足聚合订阅线路准入条件' : '未纳入聚合订阅'}</div>
                  {grantedPackages.map((pkgName) => (
                    <Chip key={pkgName} size="sm" variant="flat" color="secondary" className="h-5 text-[11px]">
                      📦 套餐：{pkgName}
                    </Chip>
                  ))}
                  {hasManualGrant && (
                    <Chip size="sm" variant="flat" color="default" className="h-5 text-[11px]">
                      手工分配
                    </Chip>
                  )}
                </div>
                {ln.includedByAggregate
                  ? <div className="mt-1 text-default-600">线路准入条件已满足；生成器或不同客户端格式仍可能过滤个别协议。</div>
                  : <div className="mt-1 text-default-600">{getSubscriptionDiagnosticReasonLabel(ln.excludeReason, packageBlockedReason)} {ln.recoveryHint}</div>}
              </div>;
              const line = legacyLine;
              const url = subUrl(line.subToken);
              const isRelay = line.type === 'relay';
              const matchedDiagnostic = diagnostic;
              return (
                <div key={idx} className="tms-subpanel border border-default-200 rounded-lg p-3 space-y-2">
                  {matchedDiagnostic ? <div className="rounded-lg border border-default-200 p-3 text-sm" role="status">
                    <div className="font-semibold">{matchedDiagnostic.includedByAggregate ? '满足聚合订阅线路准入条件' : '未纳入聚合订阅'}</div>
                    {!matchedDiagnostic.includedByAggregate && <div className="mt-1 text-default-600">{getSubscriptionDiagnosticReasonLabel(matchedDiagnostic.excludeReason, packageBlockedReason)} {matchedDiagnostic.recoveryHint}</div>}
                    {matchedDiagnostic.includedByAggregate && <div className="mt-1 text-default-600">这只表示线路满足账号、线路及协议类型的准入条件；生成器或不同客户端格式仍可能过滤个别协议。</div>}
                  </div> : <div className="rounded-lg border border-default-200 p-3 text-sm text-default-600" role="status">线路诊断暂不可用，无法确认是否纳入聚合订阅。请刷新页面或联系管理员。</div>}
                  <div className="flex items-center gap-2 flex-wrap">
                  <Chip size="sm" variant="flat" color={isRelay ? 'warning' : 'primary'}>
                      {isRelay ? `🔀 中转${line.landingName ? '→' + line.landingName : ''}` : '🖥️ 直连'}
                    </Chip>
                    <span className="font-medium truncate">{line.nodeName}</span>
                    <Chip size="sm" variant="flat">{line.protocolCount} 协议</Chip>
                    {line.lineStatus === 0 && (
                      <Chip size="sm" variant="flat" color="danger">已停用</Chip>
                    )}
                    {grantedPackages.map((pkgName) => (
                      <Chip key={pkgName} size="sm" variant="flat" color="secondary">
                        📦 套餐：{pkgName}
                      </Chip>
                    ))}
                    {hasManualGrant && grantedPackages.length > 0 && (
                      <Chip size="sm" variant="flat" color="default">
                        手工分配
                      </Chip>
                    )}
                  </div>
                  <Input
                    readOnly
                    size="sm"
                    value={url}
                    onClick={(e: any) => { if (e.target?.select) e.target.select(); }}
                  />
                  <div className="flex gap-2 items-start">
                    <Button
                      size="sm"
                      color="primary"
                      onPress={async () => {
                        (await copyTextToClipboard(url))
                          ? toast.success('已复制这条订阅')
                          : toast.error('复制失败,点框内已全选,按 Ctrl+C');
                      }}
                    >
                      复制这条
                    </Button>
                    <SubQrToggle url={url} />
                    <Button
                      size="sm"
                      variant="flat"
                      onPress={async () => {
                        (await copyTextToClipboard(clashUrl(ln.subToken)))
                          ? toast.success('已复制 Clash / Mihomo 订阅')
                          : toast.error('复制失败');
                      }}
                    >
                      Clash 版
                    </Button>
                    <Button
                      size="sm"
                      color="warning"
                      variant="light"
                      onPress={async () => {
                        if (subUserId == null) return;
                        if (!confirm(`确定重置「${ln.nodeName}」的订阅链接？\n旧链接将立刻失效（端口与流量不受影响）。`)) return;
                        const res = await resetSubToken({ userId: subUserId, nodeId: ln.nodeId, landingId: ln.landingId ?? null });
                        if (res.code === 0) {
                          toast.success('已重置该线路订阅链接');
                          await reloadSubLines(subUserId);
                        } else {
                          toast.error(res.msg || '重置失败');
                        }
                      }}
                    >
                      重置链接
                    </Button>
                    <div className="flex-1" />
                    {/* 收回这条线路的入口。停用是可逆的:UUID 和端口都留着,
                        恢复之后对方手上的订阅原样能用;删除会把端口也释放掉,
                        以后要再给他用就得重新分配、重新发链接。 */}
                    {/* 续费:改额度/到期,不动 UUID 和端口 —— 车友不用重导订阅。
                        这一页的线路行本身就在弹窗里,再套一层 Modal 很别扭,
                        所以沿用这个文件已有的 confirm/prompt 风格。
                        要连限速一起改,用客户端「车友」页那个完整表单。 */}
                    <Button
                      size="sm"
                      variant="flat"
                      onPress={async () => {
                        if (subUserId == null) return;
                        const curFlow = ln.quotaGb ?? 0;
                        const fRaw = prompt(`「${ln.nodeName}」流量额度(G,0=不限)\n已用的不会清零,这里改的是天花板`, String(curFlow));
                        if (fRaw === null) return;
                        if (fRaw.trim() === '') { toast.error('流量要填数字'); return; }
                        const flow = Number(fRaw.trim());
                        if (!Number.isFinite(flow) || flow < 0) { toast.error('流量要填数字'); return; }
                        const leftDays = ln.lineExpTime ? Math.max(0, Math.ceil((ln.lineExpTime - Date.now()) / 86400000)) : 0;
                        const dRaw = prompt('还有多少天到期(0=永久)\n从现在起算,不是往原到期上加', String(leftDays));
                        if (dRaw === null) return;
                        if (dRaw.trim() === '') { toast.error('天数要填数字'); return; }
                        const days = Number(dRaw.trim());
                        if (!Number.isFinite(days) || days < 0) { toast.error('天数要填数字'); return; }
                        const res = await updateLine(subUserId, ln.nodeId, ln.landingId ?? null, {
                          flow, expTime: days > 0 ? Date.now() + days * 86400000 : 0,
                        });
                        if (res.code === 0) {
                          // 后端会顺带判断改完还该不该停,如实转述 —— 别让人以为续了就一定活了
                          const d: any = res.data || {};
                          if (d.status === 0) toast.error(`改好了,但这条线仍是停用:${d.reason || '未达到恢复条件'}`);
                          else toast.success(d.resumed ? '已续费,线路已恢复' : '已续费');
                          await reloadSubLines(subUserId);
                        } else {
                          toast.error(res.msg || '续费失败');
                        }
                      }}
                    >
                      续费
                    </Button>
                    <Button
                      size="sm"
                      variant="flat"
                      color={line.lineStatus === 0 ? 'success' : 'warning'}
                      onPress={async () => {
                        if (subUserId == null) return;
                        const to = line.lineStatus === 0 ? 1 : 0;
                        const pkgWarn = getLinePackageGrantWarning(grantedPackages, '停用');
                        if (to === 0 && !confirm(`停用「${line.nodeName}」这条线路?\n对方立刻就连不上了,流量和到期都留着,随时可以恢复。${pkgWarn}`)) return;
                        const res = await setLineStatus(subUserId, line.nodeId, line.landingId ?? null, to);
                        if (res.code === 0) {
                          toast.success(to === 0 ? '已停用这条线路' : '已恢复这条线路');
                          await reloadSubLines(subUserId);
                        } else {
                          toast.error(res.msg || '操作失败');
                        }
                      }}
                    >
                      {line.lineStatus === 0 ? '恢复' : '停用'}
                    </Button>
                    <Button
                      size="sm"
                      variant="light"
                      color="danger"
                      onPress={async () => {
                        if (subUserId == null) return;
                        const pkgWarn = getLinePackageGrantWarning(grantedPackages, '删除');
                        if (!confirm(`彻底删除「${line.nodeName}」这条线路?\n该线路下 ${line.protocolCount} 个协议的分配和转发会一并删掉,端口释放。\n这一步不可逆,以后要再给他用得重新分配。${pkgWarn}`)) return;
                        const res = await deleteLine(subUserId, line.nodeId, line.landingId ?? null);
                        if (res.code === 0) {
                          toast.success('已收回这条线路');
                          await reloadSubLines(subUserId);
                        } else {
                          toast.error(res.msg || '删除失败');
                        }
                      }}
                    >
                      删除
                    </Button>
                  </div>
                  {Array.isArray(ln.protocols) && ln.protocols.length > 0 && (
                    <div className="flex flex-wrap items-center gap-1.5 pt-1">
                      <span className="text-xs text-default-400">已分协议:</span>
                      {ln.protocols.map((p: any) => (
                        <Chip
                          key={p.id}
                          size="sm"
                          variant="flat"
                          color={p.protocol === 'socks' ? 'warning' : 'secondary'}
                          onClose={async () => {
                            if (subUserId == null) return;
                            const label = `${p.protocol.toUpperCase()}${p.remark ? ` (${p.remark})` : ''}`;
                            if (!confirm(`确定单独收回该用户的「${ln.nodeName} - ${label}」协议？\n其它已分配协议不受影响。`)) return;
                            const res = await unassignInboundUser(p.id);
                            if (res.code === 0) {
                              toast.success(`已收回协议 ${label}`);
                              await reloadSubLines(subUserId);
                            } else {
                              toast.error(res.msg || '收回失败');
                            }
                          }}
                        >
                          {p.protocol === 'socks' ? 'SOCKS5' : p.protocol === 'shadowsocks' ? 'SS-2022' : p.protocol.toUpperCase()}
                          {p.remark ? ` (${p.remark})` : ''}
                        </Chip>
                      ))}
                    </div>
                  )}
                  {subQuantumultXEnabled && <QuanxSubscription base={subBase} token={ln.subToken} />}
                </div>
              );
            })}
            {subLineDiagnostics === null && <div className="rounded-lg border border-default-200 p-3 text-sm text-default-600" role="status">线路诊断暂不可用，未显示的线路原因无法确认。请刷新页面或联系管理员。</div>}
            <SocksNodesSection
              nodes={subSocksNodes}
              onResetPassword={async (item) => {
                if (subUserId == null || item.inboundUserId == null) return;
                if (!confirm(`确定重置该用户的 SOCKS5 账号密码（${item.nodeName} ${item.host}:${item.port}）？\n旧账号密码将立刻失效并自动重推节点配置。`)) return;
                const res = await resetSocksPassword(item.inboundUserId);
                if (res.code === 0) {
                  toast.success('已重置 SOCKS5 账号密码');
                  await reloadSubLines(subUserId);
                } else {
                  toast.error(res.msg || '重置失败');
                }
              }}
              onRemove={async (item) => {
                if (subUserId == null || item.inboundUserId == null) return;
                if (!confirm(`确定单独收回该用户的 SOCKS5 代理（${item.nodeName} ${item.host}:${item.port}）？`)) return;
                const res = await unassignInboundUser(item.inboundUserId);
                if (res.code === 0) {
                  toast.success('已收回该 SOCKS5 代理');
                  await reloadSubLines(subUserId);
                } else {
                  toast.error(res.msg || '收回失败');
                }
              }}
            />
            {subUserId != null && <SubAccessLogsPanel key={subUserId} userId={subUserId} />}
          </ModalBody>
          <ModalFooter>
            <Button variant="light" onPress={onSubModalClose}>关闭</Button>
          </ModalFooter>
        </ModalContent>
      </Modal>

      {/* 节点管理权限分配模态框 */}
      <Modal isOpen={isNodePermOpen} onClose={onNodePermClose} size="lg" backdrop="blur" placement="center">
        <ModalContent>
          <ModalHeader>🛡️ 分配节点管理权限 — {nodePermUser?.user}</ModalHeader>
          <ModalBody className="space-y-3">
            <div className="text-sm text-default-500">
              勾选允许该用户管理的节点。被授权后，对方登录面板会看到「协议管理」和「中转」菜单，但<b>只能查看和操作这里勾选的节点</b>，无法访问其它节点或系统设置。清空则收回全部管理权限。
            </div>
            <div className="flex items-center justify-between gap-2">
              <span className="text-xs text-default-500">
                已选 {selectedManagedNodeIds.length} / {allNodes.length} 个节点
              </span>
              <div className="flex gap-1.5">
                <Button
                  size="sm"
                  variant="flat"
                  className="h-7 min-w-0 px-2 text-xs"
                  onPress={() => setSelectedManagedNodeIds(allNodes.map((n) => n.id))}
                >
                  全选
                </Button>
                <Button
                  size="sm"
                  variant="light"
                  className="h-7 min-w-0 px-2 text-xs"
                  onPress={() => setSelectedManagedNodeIds([])}
                >
                  清空
                </Button>
              </div>
            </div>
            <div className="tms-subpanel flex flex-wrap gap-2 rounded-lg border border-default-200 p-3 max-h-64 overflow-y-auto">
              {allNodes.length === 0 ? (
                <div className="text-xs text-default-400">暂无节点</div>
              ) : (
                allNodes.map((n) => {
                  const checked = selectedManagedNodeIds.includes(n.id);
                  return (
                    <Chip
                      key={n.id}
                      size="sm"
                      color={checked ? 'primary' : 'default'}
                      variant={checked ? 'solid' : 'bordered'}
                      className="cursor-pointer select-none"
                      onClick={() =>
                        setSelectedManagedNodeIds((prev) =>
                          prev.includes(n.id) ? prev.filter((id) => id !== n.id) : [...prev, n.id]
                        )
                      }
                    >
                      {checked ? '✓ ' : ''}🖥️ {n.name}
                    </Chip>
                  );
                })
              )}
            </div>
          </ModalBody>
          <ModalFooter>
            <Button variant="light" onPress={onNodePermClose}>取消</Button>
            <Button color="primary" isLoading={nodePermSaving} onPress={handleSaveNodePerm}>
              保存权限
            </Button>
          </ModalFooter>
        </ModalContent>
      </Modal>
      {/* 用户套餐管理模态框 */}
      <UserPackageGroupsModal
        isOpen={Boolean(pkgModalUser)}
        onClose={() => setPkgModalUser(null)}
        user={pkgModalUser}
        speedLimits={speedLimits}
        onChanged={() => {
          void loadUserPackageBadges(users.map((u) => u.id));
        }}
      />
      </div>

  );
}
