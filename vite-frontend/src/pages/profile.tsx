import React, { useState, useEffect } from 'react';
import { Card, CardBody } from "@heroui/card";
import { Button } from "@heroui/button";
import { Chip } from "@heroui/chip";
import { Modal, ModalContent, ModalHeader, ModalBody, ModalFooter, useDisclosure } from "@heroui/modal";
import { Input } from "@heroui/input";
import { toast } from 'react-hot-toast';
import { useNavigate } from 'react-router-dom';
import { isWebViewFunc } from '@/utils/panel';
import { siteConfig } from '@/config/site';
import { getUserPackageInfo, updatePassword } from '@/api';
import { safeLogout } from '@/utils/logout';
import { copyTextToClipboard } from '@/utils/clipboard';
import { evaluatePasswordStrength } from '@/utils/password';
interface PasswordForm {
  newUsername: string;
  currentPassword: string;
  newPassword: string;
  confirmPassword: string;
}


interface MenuItem {
  path: string;
  label: string;
  icon: React.ReactNode;
  color: string;
  description: string;
  /** 外链:点了在新窗口打开,不走路由 */
  href?: string;
}

export default function ProfilePage() {
  const navigate = useNavigate();
  const { isOpen, onOpen, onOpenChange } = useDisclosure();
  const [username, setUsername] = useState('');
  const [isAdmin, setIsAdmin] = useState(false);
  const [accountInfo, setAccountInfo] = useState<{
    flow?: number;
    inFlow?: number;
    outFlow?: number;
    expTime?: number;
    status?: number;
  } | null>(null);
  const [passwordLoading, setPasswordLoading] = useState(false);
  const [passwordForm, setPasswordForm] = useState<PasswordForm>({
    newUsername: '',
    currentPassword: '',
    newPassword: '',
    confirmPassword: ''
  });

  useEffect(() => {
    // 获取用户信息
    const name = localStorage.getItem('name') || 'Admin';
    
    // 兼容处理：如果没有admin字段，根据role_id判断（0为管理员）
    let adminFlag = localStorage.getItem('admin') === 'true';
    if (localStorage.getItem('admin') === null) {
      const roleId = parseInt(localStorage.getItem('role_id') || '1', 10);
      adminFlag = roleId === 0;
      // 补充设置admin字段，避免下次再次判断
      localStorage.setItem('admin', adminFlag.toString());
    }
    
    setUsername(name);
    setIsAdmin(adminFlag);

    getUserPackageInfo()
      .then((res) => {
        if (res.code === 0 && res.data?.userInfo) {
          setAccountInfo(res.data.userInfo);
        }
      })
      .catch(() => {
        // 个人中心配额信息加载失败时静默降级，不影响基础功能
      });
  }, []);

  // 管理员菜单项。
  // 【为什么这几项要补进来】手机端底栏只放得下五个,其余功能一直靠这个九宫格兜底。
  // 但补的时候漏了几个:协议管理、中转、使用说明从来没有入口,手机上只能手输 URL。
  // 有人报"手机端没有协议入口",查下来其实是一批。
  // 协议已经提到底栏(比隧道高频),隧道相应挪到这里。
  const adminMenuItems: MenuItem[] = [
    {
      path: '/monitor',
      label: '监控',
      icon: (
        <svg className="w-5 h-5" fill="currentColor" viewBox="0 0 20 20">
          <path d="M2 11a1 1 0 011-1h2a1 1 0 011 1v5a1 1 0 01-1 1H3a1 1 0 01-1-1v-5zM8 7a1 1 0 011-1h2a1 1 0 011 1v9a1 1 0 01-1 1H9a1 1 0 01-1-1V7zM14 4a1 1 0 011-1h2a1 1 0 011 1v12a1 1 0 01-1 1h-2a1 1 0 01-1-1V4z" />
        </svg>
      ),
      color: 'bg-violet-100 dark:bg-violet-500/20 text-violet-600 dark:text-violet-400',
      description: '曲线、延迟、告警、状态页'
    },
    {
      path: '/relay',
      label: '中转',
      icon: (
        <svg className="w-5 h-5" fill="currentColor" viewBox="0 0 20 20">
          <path fillRule="evenodd" d="M12.293 5.293a1 1 0 011.414 0l4 4a1 1 0 010 1.414l-4 4a1 1 0 01-1.414-1.414L14.586 11H3a1 1 0 110-2h11.586l-2.293-2.293a1 1 0 010-1.414z" clipRule="evenodd" />
        </svg>
      ),
      color: 'bg-cyan-100 dark:bg-cyan-500/20 text-cyan-600 dark:text-cyan-400',
      description: '通过前置节点中转到落地'
    },
    {
      path: '/tunnel',
      label: '隧道管理',
      icon: (
        <svg className="w-5 h-5" fill="currentColor" viewBox="0 0 20 20">
          <path fillRule="evenodd" d="M12.586 4.586a2 2 0 112.828 2.828l-3 3a2 2 0 01-2.828 0 1 1 0 00-1.414 1.414 4 4 0 005.656 0l3-3a4 4 0 00-5.656-5.656l-1.5 1.5a1 1 0 101.414 1.414l1.5-1.5zm-5 5a2 2 0 012.828 0 1 1 0 101.414-1.414 4 4 0 00-5.656 0l-3 3a4 4 0 105.656 5.656l1.5-1.5a1 1 0 10-1.414-1.414l-1.5 1.5a2 2 0 11-2.828-2.828l3-3z" clipRule="evenodd" />
        </svg>
      ),
      color: 'bg-green-100 dark:bg-green-500/20 text-green-600 dark:text-green-400',
      description: '端口转发与隧道转发'
    },
    {
      path: '/my-sub',
      label: '我的订阅',
      icon: (
        <svg className="w-5 h-5" fill="currentColor" viewBox="0 0 20 20">
          <path fillRule="evenodd" d="M3 4a1 1 0 011-1h12a1 1 0 011 1v2a1 1 0 01-1 1H4a1 1 0 01-1-1V4zm0 5a1 1 0 011-1h6a1 1 0 011 1v6a1 1 0 01-1 1H4a1 1 0 01-1-1V9zm9 0a1 1 0 011-1h3a1 1 0 011 1v1a1 1 0 01-1 1h-3a1 1 0 01-1-1V9zm0 5a1 1 0 011-1h3a1 1 0 011 1v1a1 1 0 01-1 1h-3a1 1 0 01-1-1v-1z" clipRule="evenodd" />
        </svg>
      ),
      color: 'bg-indigo-100 dark:bg-indigo-500/20 text-indigo-600 dark:text-indigo-400',
      description: '自己的订阅链接'
    },
    {
      path: '/guide',
      label: '使用说明',
      icon: (
        <svg className="w-5 h-5" fill="currentColor" viewBox="0 0 20 20">
          <path fillRule="evenodd" d="M18 10a8 8 0 11-16 0 8 8 0 0116 0zm-8-3a1 1 0 00-.867.5 1 1 0 11-1.731-1A3 3 0 0113 8a3.001 3.001 0 01-2 2.83V11a1 1 0 11-2 0v-1a1 1 0 011-1 1 1 0 100-2zm0 8a1 1 0 100-2 1 1 0 000 2z" clipRule="evenodd" />
        </svg>
      ),
      color: 'bg-slate-100 dark:bg-slate-500/20 text-slate-600 dark:text-slate-400',
      description: '面板使用说明'
    },
    {
      path: '/limit',
      label: '限速管理',
      icon: (
        <svg className="w-5 h-5" fill="currentColor" viewBox="0 0 20 20">
          <path fillRule="evenodd" d="M10 18a8 8 0 100-16 8 8 0 000 16zm1-12a1 1 0 10-2 0v4a1 1 0 00.293.707l2.828 2.829a1 1 0 101.415-1.415L11 9.586V6z" clipRule="evenodd" />
        </svg>
      ),
      color: 'bg-orange-100 dark:bg-orange-500/20 text-orange-600 dark:text-orange-400',
      description: '管理用户限速策略'
    },
    {
      path: '/user',
      label: '用户管理',
      icon: (
        <svg className="w-5 h-5" fill="currentColor" viewBox="0 0 20 20">
          <path d="M9 6a3 3 0 11-6 0 3 3 0 016 0zM17 6a3 3 0 11-6 0 3 3 0 016 0zM12.93 17c.046-.327.07-.66.07-1a6.97 6.97 0 00-1.5-4.33A5 5 0 0119 16v1h-6.07zM6 11a5 5 0 015 5v1H1v-1a5 5 0 015-5z" />
        </svg>
      ),
      color: 'bg-blue-100 dark:bg-blue-500/20 text-blue-600 dark:text-blue-400',
      description: '管理系统用户'
    },
    {
      path: '/package-group',
      label: '套餐小组',
      icon: (
        <svg className="w-5 h-5" fill="currentColor" viewBox="0 0 20 20">
          <path d="M7 3a1 1 0 000 2h6a1 1 0 100-2H7zM4 7a1 1 0 011-1h10a1 1 0 110 2H5a1 1 0 01-1-1zM2 11a2 2 0 012-2h12a2 2 0 012 2v4a2 2 0 01-2 2H4a2 2 0 01-2-2v-4z" />
        </svg>
      ),
      color: 'bg-emerald-100 dark:bg-emerald-500/20 text-emerald-600 dark:text-emerald-400',
      description: '打包节点与批量授权'
    },
    {
      path: '/config',
      label: '网站配置',
      icon: (
        <svg className="w-5 h-5" fill="currentColor" viewBox="0 0 20 20">
          <path fillRule="evenodd" d="M11.49 3.17c-.38-1.56-2.6-1.56-2.98 0a1.532 1.532 0 01-2.286.948c-1.372-.836-2.942.734-2.106 2.106.54.886.061 2.042-.947 2.287-1.561.379-1.561 2.6 0 2.978a1.532 1.532 0 01.947 2.287c-.836 1.372.734 2.942 2.106 2.106a1.532 1.532 0 012.287.947c.379 1.561 2.6 1.561 2.978 0a1.533 1.533 0 012.287-.947c1.372.836 2.942-.734 2.106-2.106a1.533 1.533 0 01.947-2.287c1.561-.379 1.561-2.6 0-2.978a1.532 1.532 0 01-.947-2.287c.836-1.372-.734-2.942-2.106-2.106a1.532 1.532 0 01-2.287-.947zM10 13a3 3 0 100-6 3 3 0 000 6z" clipRule="evenodd" />
        </svg>
      ),
      color: 'bg-purple-100 dark:bg-purple-500/20 text-purple-600 dark:text-purple-400',
      description: '配置网站设置'
    }
  ];

  // 退出登录
  const handleLogout = () => {
    safeLogout();
    navigate('/', { replace: true });
  };

  // 密码表单验证
  const validatePasswordForm = (): boolean => {
    const trimmedUser = passwordForm.newUsername.trim();
    if (!trimmedUser) {
      toast.error('请输入新用户名');
      return false;
    }
    if (trimmedUser.length < 3 || trimmedUser.length > 32) {
      toast.error('用户名长度需在3-32位之间');
      return false;
    }
    if (!passwordForm.currentPassword || !passwordForm.currentPassword.trim()) {
      toast.error('请输入当前密码');
      return false;
    }
    if (!passwordForm.newPassword || !passwordForm.newPassword.trim()) {
      toast.error('请输入新密码');
      return false;
    }
    if (passwordForm.newPassword.length < 6 || passwordForm.newPassword.length > 64) {
      toast.error('新密码长度需在6-64位之间');
      return false;
    }
    if (passwordForm.newPassword === passwordForm.currentPassword) {
      toast.error('新密码不能与当前密码相同');
      return false;
    }
    if (passwordForm.newPassword !== passwordForm.confirmPassword) {
      toast.error('两次输入密码不一致');
      return false;
    }
    return true;
  };

  // 提交密码修改
  const handlePasswordSubmit = async () => {
    if (passwordLoading) return;
    if (!validatePasswordForm()) return;

    setPasswordLoading(true);
    try {
      const response = await updatePassword({
        ...passwordForm,
        newUsername: passwordForm.newUsername.trim(),
      });
      if (response.code === 0) {
        toast.success('密码修改成功，请重新登录');
        onOpenChange();
        handleLogout();
      } else {
        toast.error(response.msg || '密码修改失败');
      }
    } catch (error) {
      toast.error('修改密码时发生错误');
      console.error('修改密码错误:', error);
    } finally {
      setPasswordLoading(false);
    }
  };

  // 重置密码表单
  const resetPasswordForm = () => {
    setPasswordForm({
      newUsername: '',
      currentPassword: '',
      newPassword: '',
      confirmPassword: ''
    });
  };

  const handleCopyUsername = async () => {
    if (!username) return;
    const ok = await copyTextToClipboard(username);
    if (ok) {
      toast.success('用户名已复制');
    } else {
      toast.error('复制失败，请手动复制');
    }
  };

  const passwordStrength = evaluatePasswordStrength(passwordForm.newPassword);
  const isSameAsCurrent = Boolean(
    passwordForm.currentPassword &&
      passwordForm.newPassword &&
      passwordForm.currentPassword === passwordForm.newPassword
  );
  const isConfirmMatch =
    Boolean(passwordForm.confirmPassword) &&
    passwordForm.confirmPassword === passwordForm.newPassword;

  // 计算流量使用率与到期天数
  const totalFlowBytes = (accountInfo?.flow || 0) * 1024 * 1024 * 1024;
  const usedFlowBytes = (accountInfo?.inFlow || 0) + (accountInfo?.outFlow || 0);
  const flowPercent =
    totalFlowBytes > 0 ? Math.min(100, Math.round((usedFlowBytes / totalFlowBytes) * 100)) : 0;
  const flowColor =
    flowPercent >= 90 ? 'danger' : flowPercent >= 70 ? 'warning' : 'success';

  const getExpiryChip = () => {
    if (!accountInfo?.expTime) {
      return { label: '长期有效', color: 'success' as const };
    }
    const diffDays = Math.ceil((accountInfo.expTime - Date.now()) / (1000 * 60 * 60 * 24));
    if (diffDays <= 0) {
      return { label: '已过期', color: 'danger' as const };
    }
    if (diffDays <= 7) {
      return { label: `剩余 ${diffDays} 天`, color: 'warning' as const };
    }
    return { label: `剩余 ${diffDays} 天`, color: 'primary' as const };
  };
  const expiryChip = getExpiryChip();

  return (
    <div className="px-3 lg:px-6 py-8 flex flex-col h-full">

      <div className="space-y-6 flex-1">
        {/* 用户信息卡片 */}
        <Card className="border border-gray-200 dark:border-default-200 shadow-md hover:shadow-lg transition-shadow">
          <CardBody className="p-4">
            <div className="flex items-center space-x-4">
              <div className="w-12 h-12 bg-primary-100 dark:bg-primary-900/30 rounded-full flex items-center justify-center">
                <svg className="w-6 h-6 text-primary" fill="currentColor" viewBox="0 0 20 20">
                  <path fillRule="evenodd" d="M10 9a3 3 0 100-6 3 3 0 000 6zm-7 9a7 7 0 1114 0H3z" clipRule="evenodd" />
                </svg>
              </div>
              <div className="flex-1 min-w-0">
                <div className="flex items-center gap-2 flex-wrap">
                  <h3 className="text-base font-medium text-foreground truncate">{username}</h3>
                  <Button
                    size="sm"
                    variant="flat"
                    className="h-6 min-w-0 px-2 text-xs"
                    onPress={handleCopyUsername}
                  >
                    复制用户名
                  </Button>
                </div>
                <div className="flex items-center gap-2 mt-1.5 flex-wrap">
                  <span className={`tms-mono-badge px-2 py-0.5 rounded-md text-xs font-medium ${
                    isAdmin 
                      ? 'bg-primary-100 dark:bg-primary-500/20 text-primary-700 dark:text-primary-300' 
                      : 'bg-blue-100 dark:bg-blue-500/20 text-blue-700 dark:text-blue-300'
                  }`}>
                    {isAdmin ? '管理员' : '普通用户'}
                  </span>
                  {accountInfo && (
                    <>
                      <Chip
                        size="sm"
                        variant="flat"
                        color={accountInfo.status === 1 || accountInfo.status === undefined ? 'success' : 'danger'}
                      >
                        {accountInfo.status === 1 || accountInfo.status === undefined ? '账户正常' : '已禁用'}
                      </Chip>
                      <Chip size="sm" variant="flat" color={expiryChip.color}>
                        {expiryChip.label}
                      </Chip>
                    </>
                  )}
                  <span className="text-xs text-default-500">
                    {new Date().toLocaleDateString('zh-CN')}
                  </span>
                </div>
                {accountInfo && totalFlowBytes > 0 && (
                  <div className="mt-3 space-y-1">
                    <div className="flex items-center justify-between text-xs">
                      <span className="text-default-500">流量配额使用率</span>
                      <span
                        className={`font-medium ${
                          flowColor === 'danger'
                            ? 'text-danger'
                            : flowColor === 'warning'
                              ? 'text-warning'
                              : 'text-success'
                        }`}
                      >
                        {flowPercent}%
                      </span>
                    </div>
                    <div className="h-1.5 w-full rounded-full bg-default-200 overflow-hidden">
                      <div
                        className={`h-full transition-all duration-300 ${
                          flowColor === 'danger'
                            ? 'bg-danger'
                            : flowColor === 'warning'
                              ? 'bg-warning'
                              : 'bg-success'
                        }`}
                        style={{ width: `${flowPercent}%` }}
                      />
                    </div>
                  </div>
                )}
              </div>
            </div>
          </CardBody>
        </Card>

        {/* 功能网格 */}
        <Card className="border border-gray-200 dark:border-default-200 shadow-md hover:shadow-lg transition-shadow">
          <CardBody className="p-4">
            <div className="grid grid-cols-3 gap-3">
              {/* 管理员功能 */}
              {isAdmin && adminMenuItems.map((item) => (
                <button
                  key={item.path}
                  onClick={() => item.href ? window.open(item.href, '_blank', 'noopener,noreferrer') : navigate(item.path)}
                  className="tms-profile-grid-item flex flex-col items-center p-3 rounded-2xl bg-gray-50 dark:bg-default-100 hover:bg-gray-100 dark:hover:bg-default-200 transition-colors duration-200"
                >
                  <div className={`tms-profile-grid-icon w-10 h-10 ${item.color} rounded-full flex items-center justify-center mb-2`}>
                    {item.icon}
                  </div>
                  <span className="text-xs text-foreground text-center">{item.label}</span>
                </button>
              ))}
              
              {/* 修改密码 */}
              <button
                onClick={onOpen}
                className="tms-profile-grid-item flex flex-col items-center p-3 rounded-2xl bg-gray-50 dark:bg-default-100 hover:bg-gray-100 dark:hover:bg-default-200 transition-colors duration-200"
              >
                <div className="tms-profile-grid-icon w-10 h-10 bg-blue-100 dark:bg-blue-500/20 text-blue-600 dark:text-blue-400 rounded-full flex items-center justify-center mb-2">
                  <svg className="w-5 h-5" fill="currentColor" viewBox="0 0 20 20">
                    <path fillRule="evenodd" d="M18 8a6 6 0 01-7.743 5.743L10 14l-1 1-1 1H6v2H2v-4l4.257-4.257A6 6 0 1118 8zm-6-4a1 1 0 100 2 2 2 0 012 2 1 1 0 102 0 4 4 0 00-4-4z" clipRule="evenodd" />
                  </svg>
                </div>
                <span className="text-xs text-foreground text-center">修改密码</span>
              </button>
              
              {/* 退出登录 */}
              <button
                onClick={handleLogout}
                className="tms-profile-grid-item flex flex-col items-center p-3 rounded-2xl bg-gray-50 dark:bg-default-100 hover:bg-gray-100 dark:hover:bg-default-200 transition-colors duration-200"
              >
                <div className="tms-profile-grid-icon w-10 h-10 bg-red-100 dark:bg-red-500/20 text-red-600 dark:text-red-400 rounded-full flex items-center justify-center mb-2">
                  <svg className="w-5 h-5" fill="currentColor" viewBox="0 0 20 20">
                    <path fillRule="evenodd" d="M3 3a1 1 0 00-1 1v12a1 1 0 102 0V4a1 1 0 00-1-1zm10.293 9.293a1 1 0 001.414 1.414l3-3a1 1 0 000-1.414l-3-3a1 1 0 10-1.414 1.414L14.586 9H7a1 1 0 100 2h7.586l-1.293 1.293z" clipRule="evenodd" />
                  </svg>
                </div>
                <span className="text-xs text-foreground text-center">退出登录</span>
              </button>
            </div>
          </CardBody>
        </Card>

        <div className="fixed inset-x-0 bottom-20 text-center py-4">
               <p className="text-xs text-gray-400 dark:text-gray-500">
                 Powered by <span className="text-gray-500 dark:text-gray-400">Cat Tunnel Panel</span>
               </p>
               <p className="text-xs text-gray-400 dark:text-gray-500 mt-1">
                 v{ isWebViewFunc() ? siteConfig.app_version : siteConfig.version}
               </p>
             </div>

      </div>


      


      {/* 修改密码弹窗 */}
      <Modal 
        isOpen={isOpen} 
        onOpenChange={() => {
          onOpenChange();
          resetPasswordForm();
        }}
        size="2xl"
      scrollBehavior="outside"
      backdrop="blur"
      placement="center"
      >
        <ModalContent>
          {(onClose: () => void) => (
            <>
              <ModalHeader className="flex flex-col gap-1">修改密码</ModalHeader>
              <ModalBody>
                <div className="space-y-4">
                  <Input
                    label="新用户名"
                    placeholder="请输入新用户名（至少3位）"
                    value={passwordForm.newUsername}
                    onChange={(e: React.ChangeEvent<HTMLInputElement>) => setPasswordForm(prev => ({ ...prev, newUsername: e.target.value }))}
                    variant="bordered"
                  />
                  <Input
                    label="当前密码"
                    type="password"
                    placeholder="请输入当前密码"
                    value={passwordForm.currentPassword}
                    onChange={(e: React.ChangeEvent<HTMLInputElement>) => setPasswordForm(prev => ({ ...prev, currentPassword: e.target.value }))}
                    variant="bordered"
                  />
                  <Input
                    label="新密码"
                    type="password"
                    placeholder="请输入新密码（至少6位）"
                    value={passwordForm.newPassword}
                    onChange={(e: React.ChangeEvent<HTMLInputElement>) => setPasswordForm(prev => ({ ...prev, newPassword: e.target.value }))}
                    variant="bordered"
                  />
                  {passwordForm.newPassword && (
                    <div className="space-y-1.5 -mt-2">
                      <div className="flex items-center justify-between text-xs">
                        <span className="text-default-500">密码强度（建议包含大小写字母、数字与特殊字符）</span>
                        <Chip size="sm" variant="flat" color={passwordStrength.color}>
                          {passwordStrength.label}
                        </Chip>
                      </div>
                      <div className="h-1.5 w-full rounded-full bg-default-200 overflow-hidden">
                        <div
                          className={`h-full transition-all duration-300 ${
                            passwordStrength.color === 'danger'
                              ? 'bg-danger'
                              : passwordStrength.color === 'warning'
                                ? 'bg-warning'
                                : 'bg-success'
                          }`}
                          style={{ width: `${passwordStrength.percent}%` }}
                        />
                      </div>
                      {isSameAsCurrent && (
                        <p className="text-xs text-danger-600 dark:text-danger-400">
                          新密码不能与当前密码相同
                        </p>
                      )}
                    </div>
                  )}
                  <Input
                    label="确认密码"
                    type="password"
                    placeholder="请再次输入新密码"
                    value={passwordForm.confirmPassword}
                    onChange={(e: React.ChangeEvent<HTMLInputElement>) => setPasswordForm(prev => ({ ...prev, confirmPassword: e.target.value }))}
                    variant="bordered"
                  />
                  {passwordForm.confirmPassword && (
                    <p
                      className={`text-xs -mt-2 ${
                        isConfirmMatch
                          ? 'text-success-600 dark:text-success-400'
                          : 'text-danger-600 dark:text-danger-400'
                      }`}
                    >
                      {isConfirmMatch ? '两次输入的新密码一致' : '两次输入的新密码不一致'}
                    </p>
                  )}
                </div>
              </ModalBody>
              <ModalFooter>
                <Button color="default" variant="light" onPress={onClose}>
                  取消
                </Button>
                <Button 
                  color="primary" 
                  onPress={handlePasswordSubmit}
                  isLoading={passwordLoading}
                >
                  确定
                </Button>
              </ModalFooter>
            </>
          )}
        </ModalContent>
      </Modal>
    </div>
  );
}
