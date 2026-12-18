import type { Host, HostGroupRef, ResourceGrant, ResourceGroup } from './types';

/** 主机分组归一化：后端可能返回 groups[{id,name}] / groupIds+groupNames / groupNames；统一成 {id?,name}[]。 */
export function hostGroups(h: Host): HostGroupRef[] {
  const out: HostGroupRef[] = [];
  const seen = new Set<string>();
  const add = (id: number | undefined, name: string | undefined) => {
    if (id === undefined && !name) return;
    const key = `${id ?? ''}:${name ?? ''}`;
    if (seen.has(key)) return;
    seen.add(key);
    out.push({ id, name: name || `#${id}` });
  };
  if (Array.isArray(h.groups)) {
    for (const g of h.groups) {
      if (typeof g === 'string') add(undefined, g);
      else if (g) add(g.id, g.name);
    }
  }
  const ids = Array.isArray(h.groupIds) ? h.groupIds : [];
  const names = Array.isArray(h.groupNames) ? h.groupNames : [];
  const n = Math.max(ids.length, names.length);
  for (let i = 0; i < n; i++) add(ids[i], names[i] || undefined);
  return out;
}

export function hostGroupNames(h: Host): string[] {
  return hostGroups(h).map((g) => g.name);
}

/** 资源组成员归一化：members[] 优先；否则由 hostIds/dbIds 推导（契约响应两者都给）。 */
export function groupMembers(g: ResourceGroup): ResourceGrant[] {
  const out: ResourceGrant[] = [];
  const seen = new Set<string>();
  const add = (resourceType: string, resourceId: number) => {
    const key = `${resourceType}:${resourceId}`;
    if (seen.has(key)) return;
    seen.add(key);
    out.push({ resourceType, resourceId });
  };
  if (Array.isArray(g.members) && g.members.length) {
    for (const m of g.members) add(m.resourceType, m.resourceId);
  } else {
    for (const id of g.hostIds || []) add('HOST', id);
    for (const id of g.dbIds || []) add('DB', id);
  }
  return out;
}
