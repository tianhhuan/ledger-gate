// Phase 2 publishes named SSE events for audited write operations.
const auditedTypes = [
  'auth.login', 'auth.refresh', 'auth.logout',
  'profile.updateprofile', 'profile.changepassword', 'profile.uploadavatar',
  'users.createuser', 'users.replaceuser', 'users.updateuser',
  'users.deleteuser', 'users.batchdeleteusers', 'users.setuserstatus',
  'users.resetuserpassword',
  'depts.createdept', 'depts.replacedept', 'depts.updatedept',
  'depts.deletedept',
  'roles.createrole', 'roles.replacerole', 'roles.updaterole',
  'roles.deleterole', 'roles.assignrolemenus',
  'menus.createmenu', 'menus.replacemenu', 'menus.updatemenu',
  'menus.deletemenu',
  'dicts.createdict', 'dicts.replacedict', 'dicts.updatedict',
  'dicts.deletedict', 'dicts.createdictitem', 'dicts.replacedictitem',
  'dicts.updatedictitem', 'dicts.deletedictitem',
  'session.revoked',
  'monitor.issueeventticket',
  'configs.updateadminconfig',
]

export const monitorEventTypes = auditedTypes.flatMap(type => [type, `${type}.failed`])
