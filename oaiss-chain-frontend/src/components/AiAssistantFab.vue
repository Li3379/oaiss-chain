<script setup lang="ts">
/**
 * AI 智囊悬浮入口（宿主页常驻）。
 *
 * 为什么是悬浮球而不是页面里的按钮：填报 / 交易 / 审核三页的操作列已经排满
 * （提交、修改重提、删除、审核…），再插一个按钮会挤压表格；而 AI 需要「随时可唤起」，
 * 所以用 `position: fixed` 常驻右下角，`Teleport to="body"` 避免被页面容器的
 * `overflow: hidden` 或层叠上下文裁掉。
 *
 * z-index 刻意取 1500：`App.vue` 里 `ElConfigProvider :z-index="3000"`，
 * 面板自己的抽屉必须压在对话框之下（打开时互不遮挡，也不会盖住 el-dialog）。
 *
 * 组件不接收 entityId：实体来自 `useAiContext()` 的模块级共享状态。
 * 宿主页只需在选中行时 `setAiContext`，本组件因此与任何具体页面解耦。
 */
import { computed, ref } from 'vue'
import { useRouter } from 'vue-router'
import { useI18n } from 'vue-i18n'
import { ChatDotRound } from '@element-plus/icons-vue'
import { AI_CAPABILITY, capabilitiesFor, type AiCapability } from '../config/aiCapabilities'
import { ROLE, type RoleType } from '../config/menu'
import { useAiContext, type AiContextEntityType } from '../composables/useAiContext'
import AiAssistantPanel from './AiAssistantPanel.vue'

const props = defineProps<{
  /** 当前登录角色；未登录残留时为 null，此时不渲染入口 */
  role: RoleType | null
  /** 本页标识，仅作回填（服务端不做授权判定） */
  page: string
  /** 本页实体类型，与后端 CopilotContextService 的分支一一对应 */
  entityType: AiContextEntityType
}>()

const { t } = useI18n()
const router = useRouter()
const { context } = useAiContext()

const drawerVisible = ref(false)

/**
 * 抽屉打开时的初始能力（T2）。
 *
 * <p>宿主页用 {@code open(capability)} 告诉抽屉「我是为哪项能力打开的」，
 * 例如监管面板的「AI合规画像诊断」传 ENTERPRISE_INFERENCE。
 * 不传时保持既有行为（矩阵第一项 = 政策问答），悬浮球的普通点击路径不受影响。</p>
 */
const requestedCapability = ref<AiCapability | null>(null)

/** 角色 → 角色 AI 页路径（与 router/index.ts 的四条 meta.roles 路由一致） */
const AI_ROUTE_PATHS: Record<RoleType, string> = {
  [ROLE.ENTERPRISE]: '/enterprise/ai-assistant',
  [ROLE.REVIEWER]: '/auditor/ai-assistant',
  [ROLE.THIRD_PARTY]: '/third-party/ai-assistant',
  [ROLE.ADMIN]: '/admin/ai-assistant',
}

const aiRoutePath = computed(() => (props.role ? AI_ROUTE_PATHS[props.role] : ''))

/**
 * 政策问答是无状态只读能力，无上下文也可用；其余四类能力必须先有实体。
 * 角色若连 POLICY_QA 都没有（矩阵里不存在），入口整体不渲染——
 * 给一个点开全是「先选择实体」的空面板比不显示更糟。
 */
const canAskWithoutContext = computed(() =>
  props.role ? capabilitiesFor(props.role).includes(AI_CAPABILITY.POLICY_QA) : false,
)

const canShow = computed(
  () => Boolean(props.role) && (context.value !== null || canAskWithoutContext.value),
)

/**
 * 跳角色 AI 页：context 非空时把三元组带进 query，新页面在 onMounted 里重建上下文；
 * 为空时只跳页面（不带半截参数，否则 AI 页会去请求一个拼不出主键的实体）。
 */
function openFullAssistant(): void {
  if (!props.role) return
  const query = context.value
    ? { page: props.page, entityType: props.entityType, entityId: String(context.value.entityId) }
    : {}
  void router.push({ path: aiRoutePath.value, query })
}

defineExpose({
  /**
   * 打开抽屉；可选指定落地能力。
   *
   * @param capability 打开后应选中的能力（T2）。不传 = 矩阵第一项。
   */
  open: (capability?: AiCapability) => {
    requestedCapability.value = capability ?? null
    drawerVisible.value = true
  },
  drawerVisible,
})
</script>

<template>
  <Teleport to="body">
    <button
      v-if="canShow"
      type="button"
      class="ai-fab"
      data-testid="ai-fab"
      :aria-label="t('aiAssistant.fabLabel')"
      :title="t('aiAssistant.fabHint')"
      @click="drawerVisible = true"
    >
      <el-icon class="ai-fab__icon"><ChatDotRound /></el-icon>
    </button>

    <el-drawer
      v-if="role"
      v-model="drawerVisible"
      :title="t('aiAssistant.title')"
      direction="rtl"
      size="460px"
      append-to-body
      class="ai-fab-drawer"
    >
      <AiAssistantPanel :role="role" :context="context" :initial-capability="requestedCapability" />
      <div class="ai-fab-drawer__foot">
        <el-button link type="primary" data-testid="ai-open-full" @click="openFullAssistant">
          {{ t('aiAssistant.openFullAssistant') }}
        </el-button>
      </div>
    </el-drawer>
  </Teleport>
</template>

<style scoped>
.ai-fab {
  position: fixed;
  right: var(--space-6);
  bottom: var(--space-6);
  z-index: 1500;
  display: inline-flex;
  align-items: center;
  justify-content: center;
  width: 56px;
  height: 56px;
  padding: 0;
  border: none;
  border-radius: 999px;
  background: var(--pen-action);
  color: var(--color-on-inverse);
  cursor: pointer;
  transition: transform 120ms ease, opacity 120ms ease;
}

.ai-fab:hover {
  background: var(--pen-action-hover);
}

.ai-fab:active {
  background: var(--pen-action-active);
  transform: scale(0.96);
}

/* 焦点环用内联投影形态：style-guard 已豁免 `0 0 0 Npx`，且不改变 56px 的尺寸 */
.ai-fab:focus-visible {
  outline: none;
  box-shadow: 0 0 0 2px var(--pen-action);
}

.ai-fab__icon {
  font-size: 24px;
}

.ai-fab-drawer__foot {
  display: flex;
  justify-content: flex-end;
  margin-top: var(--space-3);
  padding-top: var(--space-3);
  border-top: 1px solid var(--pen-border);
}

@media (max-width: 768px) {
  .ai-fab {
    right: var(--space-4);
    bottom: var(--space-4);
    width: 48px;
    height: 48px;
  }

  .ai-fab__icon {
    font-size: 20px;
  }
}

@media (prefers-reduced-motion: reduce) {
  .ai-fab {
    transition: none;
  }

  .ai-fab:active {
    transform: none;
  }
}
</style>
