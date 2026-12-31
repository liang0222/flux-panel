import React from 'react';
import { useNavigate, useLocation } from 'react-router-dom';
import { Button } from "@heroui/button";

import { Logo } from '@/components/icons';
import { siteConfig } from '@/config/site';

export default function H5SimpleLayout({
  children,
}: {
  children: React.ReactNode;
}) {
  const navigate = useNavigate();
  const location = useLocation();
  
  // 路由切换时回到顶部，避免上一页滚动位置保留
  React.useEffect(() => {
    try {
      window.scrollTo({ top: 0, left: 0, behavior: 'auto' });
    } catch {
      window.scrollTo(0, 0);
    }
    document.body.scrollTop = 0;
    document.documentElement.scrollTop = 0;
  }, [location.pathname]);

  const fromDashboard = location.pathname === '/flow-ranking' && location.state?.from === '/dashboard';
  const handleBack = () => {
    if (fromDashboard) {
      navigate(-1);
      return;
    }
    navigate('/profile');
  };

  return (
    <div className="mobile-shell flex flex-col min-h-screen bg-gray-100 dark:bg-black">
      {/* 顶部导航栏 */}
      <header className="bg-white dark:bg-black shadow-sm border-b border-gray-200 dark:border-gray-600 mobile-header flex-shrink-0 flex items-center justify-between px-4 relative z-10">
        <div className="flex min-w-0 items-center gap-2">
          <Button
            isIconOnly
            variant="light"
            aria-label={fromDashboard ? '返回首页' : '返回我的'}
            className="h-11 w-11"
            onPress={handleBack}
          >
            <svg className="w-5 h-5" fill="currentColor" viewBox="0 0 20 20">
              <path fillRule="evenodd" d="M12.707 5.293a1 1 0 010 1.414L9.414 10l3.293 3.293a1 1 0 01-1.414 1.414l-4-4a1 1 0 010-1.414l4-4a1 1 0 011.414 0z" clipRule="evenodd" />
            </svg>
          </Button>
          <Logo size={20} />
          <h1 className="truncate text-sm font-bold text-foreground">{siteConfig.name}</h1>
        </div>
      </header>

      {/* 主内容区域 */}
      <main className="min-w-0 flex-1 bg-gray-100 dark:bg-black">
        {children}
      </main>
    </div>
  );
}
