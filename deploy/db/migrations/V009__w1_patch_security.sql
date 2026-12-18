-- =====================================================================
-- W1 审批整改（2026-12-19）：资源组管理仅超级管理员
-- 背景：内置 OPERATOR 原来默认带 group.manage；资源组动态授权下，受限 OPERATOR 可借资源组
--       成员变更把自己无权访问的主机/DB 加入已授权给自己的组，从而实现水平越权。
-- 处置：从内置 OPERATOR 的默认权限移除 group.manage（资源组增删改/成员变更/主机分组调整
--       在代码中同时要求 superAdmin）；ADMIN 仍隐式拥有全部权限。只增迁移，不改 V004。
-- =====================================================================
DELETE FROM ROLE_PERMISSION WHERE ROLE_ID = 2 AND PERMISSION_CODE = 'group.manage';
UPDATE ROLE SET DESCRIPTION = '内置角色：主机/数据库/告警查看与修改、远程命令与导出（资源组管理为超级管理员专属）' WHERE CODE = 'OPERATOR';
