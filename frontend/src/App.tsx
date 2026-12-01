import { BrowserRouter, Link, matchPath, Navigate, Route, Routes, useLocation, useNavigate, useOutletContext, useParams } from 'react-router-dom';
import Layout from './components/Layout';
import { useEffect, useState, Suspense, lazy } from 'react';
import { historyApi, type InterviewDetail } from './api/history';
import type { Difficulty } from './components/UnifiedInterviewModal';
import type { CategoryDTO } from './api/skill';
import { Loader2 } from 'lucide-react';
import { ROUTE_PATTERNS, ROUTES } from './constants/routes';
import { authApi } from './api/auth';
import { SESSION_EXPIRED_EVENT, MODEL_CONFIGURATION_REQUIRED_EVENT, SessionExpiredError, getErrorMessage } from './api/request';
import type { UserSession } from './types/auth';
import { createUuid } from './utils/uuid';

// Lazy load components
const UploadPage = lazy(() => import('./pages/UploadPage'));
const HistoryList = lazy(() => import('./pages/HistoryPage'));
const ResumeDetailPage = lazy(() => import('./pages/ResumeDetailPage'));
const Interview = lazy(() => import('./pages/InterviewPage'));
const InterviewHistoryPage = lazy(() => import('./pages/InterviewHistoryPage'));
const KnowledgeBaseQueryPage = lazy(() => import('./pages/KnowledgeBaseQueryPage'));
const KnowledgeBaseUploadPage = lazy(() => import('./pages/KnowledgeBaseUploadPage'));
const KnowledgeBaseManagePage = lazy(() => import('./pages/KnowledgeBaseManagePage'));
const KnowledgeBaseInterviewPage = lazy(() => import('./pages/KnowledgeBaseInterviewLandingPage'));
const KnowledgeBaseInterviewQuestionsPage = lazy(() => import('./pages/KnowledgeBaseInterviewQuestionsPage'));
const KnowledgeBaseInterviewSessionPage = lazy(() => import('./pages/KnowledgeBaseInterviewSessionPage'));
const VoiceInterviewPage = lazy(() => import('./pages/VoiceInterviewPage'));
const VoiceInterviewEvaluationPage = lazy(() => import('./pages/VoiceInterviewEvaluationPage'));
const InterviewSchedulePage = lazy(() => import('./pages/InterviewSchedulePage'));
const InterviewHubPage = lazy(() => import('./pages/InterviewHubPage'));
const SettingsPage = lazy(() => import('./pages/SettingsPage'));
const LoginPage = lazy(() => import('./pages/LoginPage'));
const InterviewDetailPanel = lazy(() => import('./components/InterviewDetailPanel'));

// Loading component
const Loading = () => (
  <div className="flex items-center justify-center min-h-[50vh]">
    <div className="w-10 h-10 border-3 border-slate-200 border-t-primary-500 rounded-full animate-spin" />
  </div>
);

// 上传页面包装器
function UploadPageWrapper() {
  const navigate = useNavigate();

  return <UploadPage onBack={() => navigate(ROUTES.resumeHistory)} />;
}

// 历史记录列表包装器
function HistoryListWrapper() {
  const navigate = useNavigate();

  const handleSelectResume = (id: number) => {
    navigate(`/history/${id}`);
  };

  return <HistoryList onSelectResume={handleSelectResume} />;
}

// 简历详情包装器
function ResumeDetailWrapper() {
  const { resumeId } = useParams<{ resumeId: string }>();
  const navigate = useNavigate();
  const { openInterviewModalWithResume } = useOutletContext<{ openInterviewModalWithResume: (resumeId: number) => void }>();

  if (!resumeId) {
    return <Navigate to="/history" replace />;
  }

  const handleBack = () => {
    navigate('/history');
  };

  return (
    <ResumeDetailPage
      resumeId={parseInt(resumeId, 10)}
      onBack={handleBack}
      onStartInterview={openInterviewModalWithResume}
    />
  );
}

interface InterviewEntryState {
  resumeId?: number;
  resumeText?: string;
  sessionIdToResume?: string;
  interviewConfig?: {
    skillId?: string;
    difficulty?: Difficulty;
    questionCount?: number;
    llmProvider?: string;
    customCategories?: CategoryDTO[];
    jdText?: string;
  };
}

// 模拟面试包装器
function InterviewWrapper() {
  const { resumeId, requestId, activeSessionId } = useParams<{
    resumeId: string;
    requestId: string;
    activeSessionId: string;
  }>();
  const navigate = useNavigate();
  const location = useLocation();
  const entryState = (location.state as InterviewEntryState | undefined) ?? {};
  const [resumeText, setResumeText] = useState<string>('');
  const [loading, setLoading] = useState(true);
  const effectiveResumeId = resumeId ? parseInt(resumeId, 10) : entryState.resumeId;

  useEffect(() => {
    // 优先从location state获取resumeText
    const stateText = entryState.resumeText;
    if (stateText) {
      setResumeText(stateText);
      setLoading(false);
    } else if (effectiveResumeId) {
      // 如果没有，从API获取简历详情
      historyApi.getResumeDetail(effectiveResumeId)
        .then(resume => {
          setResumeText(resume.resumeText);
          setLoading(false);
        })
        .catch(err => {
          console.error('获取简历文本失败', err);
          setLoading(false);
        });
    } else {
      setLoading(false);
    }
  }, [effectiveResumeId, entryState.resumeText]);

  const handleBack = () => {
    if (effectiveResumeId) {
      navigate(`/history/${effectiveResumeId}`, { replace: false });
      return;
    }
    navigate('/history', { replace: false });
  };

  const handleInterviewComplete = () => {
    // 面试完成后跳转到面试记录页
    navigate('/interviews');
  };

  const handleSessionCreated = (sessionId: string) => {
    navigate(ROUTES.interviewSession(sessionId), { replace: true, state: entryState });
  };

  if (!requestId && !activeSessionId && !entryState.sessionIdToResume) {
    return (
      <Navigate
        to={ROUTES.interviewCreate(createUuid())}
        replace
        state={{ ...entryState, resumeId: effectiveResumeId }}
      />
    );
  }

  if (loading) {
    return (
      <div className="flex items-center justify-center min-h-screen">
        <div className="text-center">
          <div className="w-10 h-10 border-3 border-slate-200 border-t-primary-500 rounded-full mx-auto mb-4 animate-spin" />
          <p className="text-slate-500">加载中...</p>
        </div>
      </div>
    );
  }

  return (
    <Interview
      resumeText={resumeText}
      resumeId={effectiveResumeId}
      sessionIdToResume={activeSessionId ?? entryState.sessionIdToResume}
      requestId={requestId}
      initialConfig={entryState.interviewConfig}
      onBack={handleBack}
      onSessionCreated={handleSessionCreated}
      onInterviewComplete={handleInterviewComplete}
    />
  );
}

function App() {
  return (
    <BrowserRouter>
      <Suspense fallback={<Loading />}>
        <AppRoutes />
      </Suspense>
    </BrowserRouter>
  );
}

function AppRoutes() {
  const location = useLocation();
  const [session, setSession] = useState<UserSession | null>();
  const [sessionError, setSessionError] = useState('');
  const [modelConfigurationError, setModelConfigurationError] = useState('');
  useEffect(() => {
    const onRequired = (event: Event) => setModelConfigurationError((event as CustomEvent<string>).detail);
    window.addEventListener(MODEL_CONFIGURATION_REQUIRED_EVENT, onRequired);
    return () => window.removeEventListener(MODEL_CONFIGURATION_REQUIRED_EVENT, onRequired);
  }, []);
  useEffect(() => {
    if (location.pathname === ROUTES.settings) setModelConfigurationError('');
  }, [location.pathname]);
  const [attempt, setAttempt] = useState(0);

  useEffect(() => {
    let active = true;
    const clearSession = () => setSession(null);
    window.addEventListener(SESSION_EXPIRED_EVENT, clearSession);
    authApi.session()
      .then(user => { if (active) setSession(user); })
      .catch(error => {
        if (active && !(error instanceof SessionExpiredError)) {
          setSessionError(getErrorMessage(error));
        }
      });
    return () => {
      active = false;
      window.removeEventListener(SESSION_EXPIRED_EVENT, clearSession);
    };
  }, [attempt]);

  if (sessionError) {
    return (
      <main className="grid min-h-dvh place-items-center px-5">
        <div className="text-center">
          <p role="alert" className="mb-4">{sessionError}</p>
          <button type="button" className="rounded-lg bg-primary-600 px-4 py-2 text-white"
            onClick={() => {
              setSessionError('');
              setAttempt(value => value + 1);
            }}
          >
            重试
          </button>
        </div>
      </main>
    );
  }
  if (session === undefined) return <Loading />;

  if (session && !session.admin
      && ![ROUTES.login, ROUTES.settings, ROUTES.interviewSchedule, ROUTES.resumeUpload, ROUTES.resumeHistory,
        `${ROUTES.resumeHistory}/:resumeId`, ROUTES.interviewHub, ROUTES.interviewHistory,
        ROUTES.interview, `/${ROUTE_PATTERNS.interviewCreate}`, `/${ROUTE_PATTERNS.interviewSession}`,
        `/${ROUTE_PATTERNS.interviewLegacy}`, `/${ROUTE_PATTERNS.interviewDetail}`,
        ROUTES.voiceInterview, `/${ROUTE_PATTERNS.voiceInterviewEvaluation}`,
        ROUTES.knowledgebase, ROUTES.knowledgebaseUpload, ROUTES.knowledgebaseChat,
        ROUTES.knowledgebaseInterview, `/${ROUTE_PATTERNS.knowledgebaseInterviewSession}`,
        `/${ROUTE_PATTERNS.knowledgebaseInterviewQuestions}`,
        `/${ROUTE_PATTERNS.knowledgebaseInterviewHistory}`,
        `/${ROUTE_PATTERNS.knowledgebaseInterviewDetail}`,
      ].some(path => matchPath(path, location.pathname))) {
    return <Navigate to={ROUTES.interviewSchedule} replace />;
  }

  const from = (location.state as { from?: string } | null)?.from;
  const returnTo = session?.admin
    ? (typeof from === 'string' && /^\/(?![\\/])/.test(from) ? from : ROUTES.resumeHistory)
    : ROUTES.interviewSchedule;

  async function logout() {
    await authApi.logout();
    setSession(null);
  }

  return (
    <>
        <Routes>
          <Route path={ROUTES.login} element={session
            ? <Navigate to={returnTo} replace />
            : <LoginPage onLogin={setSession} />}
          />
          <Route path="/" element={session
            ? <Layout username={session.username} admin={session.admin} onLogout={logout} />
            : <Navigate to={ROUTES.login} replace state={{
              from: `${location.pathname}${location.search}${location.hash}`,
            }} />}
          >
            {/* 默认重定向到简历管理页面 */}
            <Route index element={<Navigate to="/history" replace />} />

            {/* 上传页面 */}
            <Route path="upload" element={<UploadPageWrapper />} />

            {/* 历史记录列表（简历库） */}
            <Route path="history" element={<HistoryListWrapper />} />

            {/* 简历详情 */}
            <Route path="history/:resumeId" element={<ResumeDetailWrapper />} />

            {/* 面试中心 */}
            <Route path={ROUTES.interviewHub.slice(1)} element={<InterviewHubPage />} />

            {/* 面试记录列表 */}
            <Route path={ROUTES.interviewHistory.slice(1)} element={<InterviewHistoryWrapper />} />

            {/* 面试详情报告 */}
            <Route path={ROUTE_PATTERNS.interviewDetail} element={<InterviewDetailPageWrapper />} />

            {/* 模拟面试（通用入口） */}
            <Route path={ROUTES.interview.slice(1)} element={<InterviewWrapper />} />

            {/* 创建中的文本面试，请求 ID 用于刷新幂等 */}
            <Route path={ROUTE_PATTERNS.interviewCreate} element={<InterviewWrapper />} />

            {/* 进行中的文本面试，刷新时按会话 ID 恢复 */}
            <Route path={ROUTE_PATTERNS.interviewSession} element={<InterviewWrapper />} />

            {/* 模拟面试 */}
            <Route path={ROUTE_PATTERNS.interviewLegacy} element={<InterviewWrapper />} />

            {/* 语音面试 */}
            <Route path={ROUTES.voiceInterview.slice(1)} element={<VoiceInterviewPageWrapper />} />

            {/* 语音面试评估报告 */}
            <Route path={ROUTE_PATTERNS.voiceInterviewEvaluation} element={<VoiceInterviewEvaluationPage />} />

            {/* 知识库管理 */}
            <Route path={ROUTES.knowledgebase.slice(1)} element={<KnowledgeBaseManagePageWrapper />} />

            {/* 知识库面试 */}
            <Route path={ROUTES.knowledgebaseInterview.slice(1)} element={<KnowledgeBaseInterviewPage />} />
            <Route path={ROUTE_PATTERNS.knowledgebaseInterviewQuestions} element={<KnowledgeBaseInterviewQuestionsPage />} />
            <Route path={ROUTE_PATTERNS.knowledgebaseInterviewHistory} element={<KnowledgeBaseInterviewHistoryWrapper />} />
            <Route path={ROUTE_PATTERNS.knowledgebaseInterviewDetail} element={<InterviewDetailPageWrapper />} />
            <Route path={ROUTE_PATTERNS.knowledgebaseInterviewSession} element={<KnowledgeBaseInterviewSessionPage />} />

            {/* 知识库上传 */}
            <Route path={ROUTES.knowledgebaseUpload.slice(1)} element={<KnowledgeBaseUploadPageWrapper />} />

            {/* 面试日程管理 */}
            <Route path={ROUTES.interviewSchedule.slice(1)} element={<InterviewSchedulePage />} />

            {/* 设置 */}
            <Route path={ROUTES.settings.slice(1)} element={<SettingsPage />} />

            {/* 问答助手（知识库聊天） */}
            <Route path={ROUTES.knowledgebaseChat.slice(1)} element={<KnowledgeBaseQueryPageWrapper />} />
          </Route>

        </Routes>
        {session && modelConfigurationError && (
          <div role="alert" className="fixed bottom-6 left-1/2 z-[100] flex max-w-[90vw] -translate-x-1/2 items-center gap-4 rounded-xl border border-amber-200 bg-amber-50 px-5 py-4 text-sm text-amber-900 shadow-lg">
            <span>{modelConfigurationError}</span>
            <Link to={ROUTES.settings} onClick={() => setModelConfigurationError('')} className="whitespace-nowrap font-semibold underline">前往设置</Link>
            <button type="button" aria-label="关闭配置提示" onClick={() => setModelConfigurationError('')}>×</button>
          </div>
        )}
    </>
  );
}

// 面试记录页面包装器
function InterviewHistoryWrapper() {
  const navigate = useNavigate();
  const { openInterviewModalWithResume } = useOutletContext<{ openInterviewModalWithResume: (resumeId: number) => void }>();

  const handleBack = () => {
    navigate('/history');
  };

  const handleViewInterview = async (sessionId: string, _resumeId?: number) => {
    navigate(`/interviews/${sessionId}`);
  };

  const handleRestartInterview = (resumeId: number) => {
    openInterviewModalWithResume(resumeId);
  };

  const handleContinueInterview = (sessionId: string) => {
    navigate(ROUTES.interviewSession(sessionId));
  };

  return <InterviewHistoryPage onBack={handleBack} onViewInterview={handleViewInterview} onRestartInterview={handleRestartInterview} onContinueInterview={handleContinueInterview} />;
}

// 知识库面试记录页面包装器
function KnowledgeBaseInterviewHistoryWrapper() {
  const navigate = useNavigate();
  const { knowledgeBaseId } = useParams<{ knowledgeBaseId: string }>();
  const id = knowledgeBaseId ? Number(knowledgeBaseId) : NaN;

  if (Number.isNaN(id)) {
    return <Navigate to="/knowledgebase-interview" replace />;
  }

  const handleBack = () => {
    navigate(`/knowledgebase-interview/${id}/questions`);
  };

  const handleViewInterview = (sessionId: string) => {
    navigate(`/knowledgebase-interview/${id}/interviews/${sessionId}`);
  };

  const handleContinueInterview = (sessionId: string) => {
    navigate(`/knowledgebase-interview/${sessionId}`, { state: { knowledgeBaseId: id } });
  };

  return (
    <InterviewHistoryPage
      knowledgeBaseId={id}
      onBack={handleBack}
      onViewInterview={handleViewInterview}
      onContinueInterview={handleContinueInterview}
    />
  );
}

// 面试详情报告页面包装器
function InterviewDetailPageWrapper() {
  const { sessionId } = useParams<{ sessionId: string }>();
  const { knowledgeBaseId } = useParams<{ knowledgeBaseId?: string }>();
  const navigate = useNavigate();
  const [interview, setInterview] = useState<InterviewDetail | null>(null);
  const [loading, setLoading] = useState(true);
  const [error, setError] = useState('');
  const backTarget = knowledgeBaseId
    ? `/knowledgebase-interview/${knowledgeBaseId}/interviews`
    : '/interviews';

  useEffect(() => {
    if (!sessionId) {
      navigate(backTarget);
      return;
    }
    historyApi.getInterviewDetail(sessionId)
      .then(detail => {
        setInterview(detail);
        setLoading(false);
      })
      .catch(() => {
        setError('加载面试详情失败');
        setLoading(false);
      });
  }, [sessionId, navigate, backTarget]);

  if (loading) {
    return (
      <div className="flex items-center justify-center min-h-[50vh]">
        <Loader2 className="w-8 h-8 text-primary-500 animate-spin" />
      </div>
    );
  }

  if (error || !interview) {
    return (
      <div className="flex items-center justify-center min-h-[50vh]">
        <div className="text-center">
          <p className="text-red-500 mb-4">{error || '面试记录不存在'}</p>
          <button
            onClick={() => navigate(backTarget)}
            className="px-5 py-2 bg-primary-500 text-white rounded-lg hover:bg-primary-600"
          >
            返回面试记录
          </button>
        </div>
      </div>
    );
  }

  return (
    <div className="max-w-4xl mx-auto">
      <div className="flex items-center gap-3 mb-6">
        <button
          onClick={() => navigate(backTarget)}
          className="p-2 text-slate-400 hover:text-slate-600 hover:bg-slate-100 rounded-lg transition-colors"
        >
          <svg className="w-5 h-5" fill="none" viewBox="0 0 24 24" stroke="currentColor">
            <path strokeLinecap="round" strokeLinejoin="round" strokeWidth={2} d="M15 19l-7-7 7-7" />
          </svg>
        </button>
        <h1 className="text-xl font-bold text-slate-900 dark:text-white">
          面试详情 #{sessionId!.slice(-8)}
        </h1>
      </div>
      <InterviewDetailPanel interview={interview} />
    </div>
  );
}
function KnowledgeBaseManagePageWrapper() {
  const navigate = useNavigate();

  const handleUpload = () => {
    navigate(ROUTES.knowledgebaseUpload);
  };

  const handleChat = () => {
    navigate('/knowledgebase/chat');
  };

  return <KnowledgeBaseManagePage onUpload={handleUpload} onChat={handleChat} />;
}

// 知识库问答页面包装器
function KnowledgeBaseQueryPageWrapper() {
  const navigate = useNavigate();
  const location = useLocation();
  const isChatMode = location.pathname === '/knowledgebase/chat';

  const handleBack = () => {
    if (isChatMode) {
      navigate('/knowledgebase');
    } else {
      navigate('/history');
    }
  };

  const handleUpload = () => {
    navigate(ROUTES.knowledgebaseUpload);
  };

  return <KnowledgeBaseQueryPage onBack={handleBack} onUpload={handleUpload} />;
}

// 知识库上传页面包装器
function KnowledgeBaseUploadPageWrapper() {
  const navigate = useNavigate();

  const handleBack = () => {
    navigate('/knowledgebase');
  };

  return <KnowledgeBaseUploadPage onBack={handleBack} />;
}

// 语音面试页面包装器
function VoiceInterviewPageWrapper() {
  return <VoiceInterviewPage />;
}

export default App;
