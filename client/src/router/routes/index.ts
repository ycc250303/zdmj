import type { CustomRoute, ElegantConstRoute, ElegantRoute } from '@elegant-router/types';
import { generatedRoutes } from '../elegant/routes';
import { layouts, views } from '../elegant/imports';
import { transformElegantRoutesToVueRoutes } from '../elegant/transform';

/**
 * custom routes
 *
 * @link https://github.com/soybeanjs/elegant-router?tab=readme-ov-file#custom-route
 */
const customRoutes: CustomRoute[] = [];

/** 栏目使用本地 SVG 图标，随应用打包并跟随菜单的选中颜色。 */
const menuIcons: Partial<Record<ElegantRoute['name'], string>> = {
  home: 'menu-home',
  'resume-import': 'menu-resume',
  'capability-profile': 'menu-profile',
  jobs: 'menu-jobs',
  matches: 'menu-matches',
  knowledge: 'menu-knowledge',
  chat: 'menu-chat'
};

/** create routes when the auth route mode is static */
export function createStaticRoutes() {
  const constantRoutes: ElegantRoute[] = [];

  const authRoutes: ElegantRoute[] = [];

  const portalRoute = generatedRoutes.find(item => item.name === 'portal');
  if (portalRoute) {
    portalRoute.component = 'layout.blank$view.portal'; // 强制使用 blank (空白全屏) 布局
    portalRoute.meta = {
      ...portalRoute.meta,
      title: 'portal',
      constant: true, // 免登录
      hideInMenu: true // 隐藏左侧菜单
    };
  }

  [...customRoutes, ...generatedRoutes].forEach(item => {
    const localIcon = menuIcons[item.name];
    if (localIcon) {
      item.meta = { title: item.name, ...item.meta, localIcon };
    }

    if (item.meta?.constant) {
      constantRoutes.push(item);
    } else {
      authRoutes.push(item);
    }
  });

  return {
    constantRoutes,
    authRoutes
  };
}

/**
 * Get auth vue routes
 *
 * @param routes Elegant routes
 */
export function getAuthVueRoutes(routes: ElegantConstRoute[]) {
  return transformElegantRoutesToVueRoutes(routes, layouts, views);
}
