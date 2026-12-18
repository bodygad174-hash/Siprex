package com.example.ai

import com.example.service.OrderedBubbleAnswer

fun interface IndependentVerifier {
    suspend fun verifyDisagreement(
        questions: List<ExtractedQuestion>,
        candidateA: ScreenScanResult,
        candidateB: ScreenScanResult
    ): ScreenScanResult?
}

/**
 * محرك القرار النهائي (AnswerDecisionEngine):
 * يختار إجابة واحدة فقط للمستخدم بعد مقارنة وتحقق حقيقي:
 * 1) إذا اتفق الموديلان: لا يُعتمد الاتفاق إلا بعد اجتياز AnswerValidator.
 * 2) إذا اختلفا: لا يختار عشوائياً أبداً — يستدعي المحقق المستقل أو يقارن نتائج الفحص الصارمة.
 * 3) إذا نجا موديل واحد فقط: يخضعه للتحقق قبل اعتماده.
 * 4) إذا فشلت الأدلة أو التحقق: يرجع VerificationFailed ولا يختلق إجابة.
 */
class AnswerDecisionEngine(
    private val validator: AnswerValidator = AnswerValidator(),
    private val independentVerifier: IndependentVerifier? = null
) {
    suspend fun decide(
        questions: List<ExtractedQuestion>,
        execution: ParallelFallbackExecution
    ): DecisionOutcome {
        val candidateA = execution.hydrogenCandidate
        val candidateB = execution.astraCandidate

        // حالة نجاح موديل واحد فقط
        if (candidateA != null && candidateB == null) {
            return validateSingleCandidate(questions, candidateA.parsedResult)
        }
        if (candidateB != null && candidateA == null) {
            return validateSingleCandidate(questions, candidateB.parsedResult)
        }
        if (candidateA == null || candidateB == null) {
            return DecisionOutcome.VerificationFailed("لم تتوفر إجابة من أي نموذج بديل")
        }

        val resultA = candidateA.parsedResult
        val resultB = candidateB.parsedResult
        val (reportA, codeRepA) = validator.verifyProgrammingCandidate(questions, resultA)
        val (reportB, codeRepB) = validator.verifyProgrammingCandidate(questions, resultB)

        val agreed = validator.areSemanticallyEquivalent(resultA.answers, resultB.answers)
        if (agreed) {
            // لا نعتمد الاتفاق أعمى: يجب أن يجتاز الفحص فعلياً
            if (reportA.isValid && reportB.isValid) {
                val chosen = if (reportA.score >= reportB.score) resultA else resultB
                val chosenCodeRep = if (reportA.score >= reportB.score) codeRepA else codeRepB
                return DecisionOutcome.VerifiedSingleAnswer(
                    answers = chosen.answers,
                    userAnswerCheck = mergeAnswerCheck(resultA.userAnswerCheck, resultB.userAnswerCheck),
                    detectedUserInput = chosen.detectedUserInput.ifBlank { resultB.detectedUserInput },
                    isCurrentQuestionAnswered = resultA.isCurrentQuestionAnswered || resultB.isCurrentQuestionAnswered,
                    explanation = chosen.explanation ?: resultB.explanation,
                    agreed = true,
                    confidenceLabel = "VERIFIED_AGREEMENT",
                    formattedSolution = chosen.formattedSolution?.copy(
                        verificationReport = chosenCodeRep ?: chosen.formattedSolution.verificationReport
                    ),
                    verificationReport = chosenCodeRep ?: chosen.verificationReport
                )
            }
            // كلاهما اتفق لكن التحقق أظهر مشكلة -> محاولة تحقق مستقلة
            val verified = independentVerifier?.verifyDisagreement(questions, resultA, resultB)
            if (verified != null) {
                val (indReport, indCodeRep) = validator.verifyProgrammingCandidate(questions, verified)
                if (indReport.isValid) {
                    return DecisionOutcome.VerifiedSingleAnswer(
                        answers = verified.answers,
                        userAnswerCheck = verified.userAnswerCheck,
                        detectedUserInput = verified.detectedUserInput,
                        isCurrentQuestionAnswered = verified.isCurrentQuestionAnswered,
                        explanation = verified.explanation,
                        agreed = false,
                        confidenceLabel = "INDEPENDENT_VERIFIER_REPAIRED",
                        formattedSolution = verified.formattedSolution?.copy(
                            verificationReport = indCodeRep ?: verified.formattedSolution.verificationReport
                        ),
                        verificationReport = indCodeRep ?: verified.verificationReport
                    )
                }
            }
            return DecisionOutcome.VerificationFailed("اتفق النموذجان على نتيجة لم تجتز فحص الصحة")
        }

        // حالة الاختلاف: لا اختيار عشوائي! نستدعي التحقق المستقل أولاً ثم نقارن مع الفحص الحتمي
        val independentResult = independentVerifier?.verifyDisagreement(questions, resultA, resultB)
        if (independentResult != null) {
            val (indReport, indCodeRep) = validator.verifyProgrammingCandidate(questions, independentResult)
            if (indReport.isValid) {
                return DecisionOutcome.VerifiedSingleAnswer(
                    answers = independentResult.answers,
                    userAnswerCheck = independentResult.userAnswerCheck,
                    detectedUserInput = independentResult.detectedUserInput,
                    isCurrentQuestionAnswered = independentResult.isCurrentQuestionAnswered,
                    explanation = independentResult.explanation,
                    agreed = false,
                    confidenceLabel = "INDEPENDENT_TIEBREAKER_VERIFIED",
                    formattedSolution = independentResult.formattedSolution?.copy(
                        verificationReport = indCodeRep ?: independentResult.formattedSolution.verificationReport
                    ),
                    verificationReport = indCodeRep ?: independentResult.verificationReport
                )
            }
        }

        // إذا فشل/غاب المحقق المستقل: نعتمد فقط الموديل الذي اجتاز فحص الصحة بينما فشل الآخر بوضوح
        return when {
            reportA.isValid && !reportB.isValid -> DecisionOutcome.VerifiedSingleAnswer(
                answers = resultA.answers,
                userAnswerCheck = resultA.userAnswerCheck,
                detectedUserInput = resultA.detectedUserInput,
                isCurrentQuestionAnswered = resultA.isCurrentQuestionAnswered,
                explanation = resultA.explanation,
                agreed = false,
                confidenceLabel = "SINGLE_VALID_SURVIVOR",
                formattedSolution = resultA.formattedSolution?.copy(
                    verificationReport = codeRepA ?: resultA.formattedSolution.verificationReport
                ),
                verificationReport = codeRepA ?: resultA.verificationReport
            )
            reportB.isValid && !reportA.isValid -> DecisionOutcome.VerifiedSingleAnswer(
                answers = resultB.answers,
                userAnswerCheck = resultB.userAnswerCheck,
                detectedUserInput = resultB.detectedUserInput,
                isCurrentQuestionAnswered = resultB.isCurrentQuestionAnswered,
                explanation = resultB.explanation,
                agreed = false,
                confidenceLabel = "SINGLE_VALID_SURVIVOR",
                formattedSolution = resultB.formattedSolution?.copy(
                    verificationReport = codeRepB ?: resultB.formattedSolution.verificationReport
                ),
                verificationReport = codeRepB ?: resultB.verificationReport
            )
            else -> DecisionOutcome.VerificationFailed(
                "تعارضت الإجابتان ولم تتوفر أدلة تحقق كافية للحسم"
            )
        }
    }

    private suspend fun validateSingleCandidate(
        questions: List<ExtractedQuestion>,
        result: ScreenScanResult
    ): DecisionOutcome {
        val (report, codeRep) = validator.verifyProgrammingCandidate(questions, result)
        return if (report.isValid && result.answers.isNotEmpty()) {
            DecisionOutcome.VerifiedSingleAnswer(
                answers = result.answers,
                userAnswerCheck = result.userAnswerCheck,
                detectedUserInput = result.detectedUserInput,
                isCurrentQuestionAnswered = result.isCurrentQuestionAnswered,
                explanation = result.explanation,
                agreed = false,
                confidenceLabel = "SURVIVING_MODEL_VALIDATED",
                formattedSolution = result.formattedSolution?.copy(
                    verificationReport = codeRep ?: result.formattedSolution.verificationReport
                ),
                verificationReport = codeRep ?: result.verificationReport
            )
        } else {
            DecisionOutcome.VerificationFailed("الإجابة المتاحة لم تجتز التحقق")
        }
    }

    private fun mergeAnswerCheck(a: UserAnswerCheck, b: UserAnswerCheck): UserAnswerCheck {
        return when {
            a == b -> a
            a == UserAnswerCheck.WRONG || b == UserAnswerCheck.WRONG -> UserAnswerCheck.WRONG
            a == UserAnswerCheck.CORRECT && b != UserAnswerCheck.WRONG -> UserAnswerCheck.CORRECT
            b == UserAnswerCheck.CORRECT && a != UserAnswerCheck.WRONG -> UserAnswerCheck.CORRECT
            else -> UserAnswerCheck.UNKNOWN
        }
    }
}
