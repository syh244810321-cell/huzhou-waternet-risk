<script setup lang="ts">
import { ref, computed, onMounted } from 'vue'
import { ElMessage, ElMessageBox } from 'element-plus'
import { Plus } from '@element-plus/icons-vue'
import StatPills from '@/components/common/StatPills.vue'
import { useAuthStore } from '@/stores/auth'
import {
  fetchUserList,
  createUser,
  updateUser,
  deleteUser,
  resetUserPassword,
  assignUserRole,
} from '@/api/user'
import { fetchRoleList } from '@/api/role'
import type { UserInfoResponse } from '@/types/auth'
import type { RoleResponse } from '@/api/role'

/** 用户管理（管理员） */
const auth = useAuthStore()
const loading = ref(false)
const users = ref<UserInfoResponse[]>([])
const roles = ref<RoleResponse[]>([])
const dialogVisible = ref(false)
const form = ref({ username: '', password: '', phone: '', roleId: 0 })

/** 概览计数：列表是整表返回的，直接前端统计即可，不必额外调接口 */
const enabledCount = computed(() => users.value.filter((u) => u.userStatus).length)
const disabledCount = computed(() => users.value.filter((u) => !u.userStatus).length)

async function loadData() {
  loading.value = true
  try {
    users.value = await fetchUserList()
  } finally {
    loading.value = false
  }
}

async function loadRoles() {
  roles.value = await fetchRoleList()
}

function openCreate() {
  form.value = { username: '', password: '', phone: '', roleId: roles.value[0]?.roleId ?? 0 }
  dialogVisible.value = true
}

async function handleCreate() {
  await createUser(form.value)
  ElMessage.success('用户已创建')
  dialogVisible.value = false
  loadData()
}

async function toggleStatus(row: UserInfoResponse) {
  await updateUser(row.userId, { userStatus: !row.userStatus })
  ElMessage.success('状态已更新')
  loadData()
}

async function handleResetPwd(row: UserInfoResponse) {
  const { value } = await ElMessageBox.prompt('请输入新密码', `重置 ${row.username} 密码`, {
    inputType: 'password',
  })
  if (!value) return
  await resetUserPassword(row.userId, { newPassword: value })
  ElMessage.success('密码已重置')
}

async function handleDelete(row: UserInfoResponse) {
  await ElMessageBox.confirm(`确定删除用户 ${row.username}？`, '提示', { type: 'warning' })
  await deleteUser(row.userId)
  ElMessage.success('已删除')
  loadData()
}

async function changeRole(row: UserInfoResponse, roleId: number) {
  await assignUserRole(row.userId, { roleId })
  ElMessage.success('角色已分配（下次登录生效）')
  loadData()
}

onMounted(async () => {
  await loadRoles()
  await loadData()
})
</script>

<template>
  <div class="page-container">
    <div class="page-header">
      <div>
        <h2>用户管理</h2>
        <p class="page-desc">系统账号与角色分配，角色决定可见菜单与操作权限</p>
      </div>
      <el-button
        v-if="auth.hasPerm('btn:user:create')"
        type="primary"
        :icon="Plus"
        @click="openCreate"
      >
        新增用户
      </el-button>
    </div>

    <!-- KPI 胶囊条：替代四张孤岛统计卡 -->
    <StatPills
      :pills="[
        { label: '用户总数', value: users.length, color: '#185fa5' },
        { label: '已启用', value: enabledCount, color: '#16a34a' },
        { label: '已禁用', value: disabledCount, color: '#64748b' },
        { label: '角色数', value: roles.length, color: '#0284c7' },
      ]"
    />

    <div class="page-card table-card">
      <el-table v-loading="loading" :data="users">
        <el-table-column prop="userId" label="ID" width="70" />
        <el-table-column prop="username" label="用户名" min-width="150">
          <template #default="{ row }">
            <span class="user-cell">
              <span class="user-cell__avatar">{{ (row.username ?? '?').charAt(0).toUpperCase() }}</span>
              <span class="user-cell__name">{{ row.username }}</span>
            </span>
          </template>
        </el-table-column>
        <el-table-column prop="roleName" label="角色" width="130">
          <template #default="{ row }">
            <el-tag size="small" effect="plain" round>{{ row.roleName ?? '未分配' }}</el-tag>
          </template>
        </el-table-column>
        <el-table-column prop="phone" label="手机号" width="140">
          <template #default="{ row }">{{ row.phone || '—' }}</template>
        </el-table-column>
        <el-table-column label="状态" width="100">
          <template #default="{ row }">
            <span class="status" :class="row.userStatus ? 'status--on' : 'status--off'">
              <span class="status__dot" />{{ row.userStatus ? '启用' : '禁用' }}
            </span>
          </template>
        </el-table-column>
        <el-table-column prop="createTime" label="创建时间" min-width="170" />
        <el-table-column label="操作" width="340" fixed="right">
          <template #default="{ row }">
            <el-select
              v-if="auth.hasPerm('api:user:assign-role')"
              :model-value="row.roleId"
              size="small"
              style="width: 112px; margin-right: 8px"
              @change="(v: number) => changeRole(row, v)"
            >
              <el-option v-for="r in roles" :key="r.roleId" :label="r.roleName" :value="r.roleId" />
            </el-select>
            <el-button v-if="auth.hasPerm('btn:user:edit')" link @click="toggleStatus(row)">
              {{ row.userStatus ? '禁用' : '启用' }}
            </el-button>
            <el-button v-if="auth.hasPerm('btn:user:reset-pwd')" link type="primary" @click="handleResetPwd(row)">重置密码</el-button>
            <el-button v-if="auth.hasPerm('btn:user:delete')" link type="danger" @click="handleDelete(row)">删除</el-button>
          </template>
        </el-table-column>
      </el-table>
    </div>

    <el-drawer v-model="dialogVisible" title="新增用户" size="400px">
      <el-form label-width="80px">
        <el-form-item label="用户名"><el-input v-model="form.username" /></el-form-item>
        <el-form-item label="密码"><el-input v-model="form.password" type="password" show-password /></el-form-item>
        <el-form-item label="手机号"><el-input v-model="form.phone" /></el-form-item>
        <el-form-item label="角色">
          <el-select v-model="form.roleId" style="width: 100%">
            <el-option v-for="r in roles" :key="r.roleId" :label="r.roleName" :value="r.roleId" />
          </el-select>
        </el-form-item>
      </el-form>
      <template #footer>
        <el-button @click="dialogVisible = false">取消</el-button>
        <el-button type="primary" @click="handleCreate">确定</el-button>
      </template>
    </el-drawer>
  </div>
</template>

<style scoped lang="scss">
@use '@/styles/variables.scss' as *;

.page-desc {
  margin: 6px 0 0;
  font-size: 13px;
  color: $text-secondary;
}

.table-card {
  padding: 8px 20px 18px;
}

/* 用户名：首字母头像 + 名字，比纯文本更容易定位到人 */
.user-cell {
  display: inline-flex;
  align-items: center;
  gap: 9px;

  &__avatar {
    flex: 0 0 auto;
    width: 26px;
    height: 26px;
    border-radius: 50%;
    display: flex;
    align-items: center;
    justify-content: center;
    font-size: 12px;
    font-weight: 600;
    color: #fff;
    background: linear-gradient(145deg, $primary-hover, $primary-color);
  }

  &__name {
    font-weight: 600;
    color: $text-primary;
  }
}

.status {
  display: inline-flex;
  align-items: center;
  gap: 6px;
  font-size: 13px;

  &__dot {
    width: 6px;
    height: 6px;
    border-radius: 50%;
  }

  &--on {
    color: $success;

    .status__dot {
      background: $success;
      box-shadow: 0 0 0 3px rgba(22, 163, 74, 0.14);
    }
  }

  &--off {
    color: $text-tertiary;

    .status__dot {
      background: $text-tertiary;
    }
  }
}
</style>
