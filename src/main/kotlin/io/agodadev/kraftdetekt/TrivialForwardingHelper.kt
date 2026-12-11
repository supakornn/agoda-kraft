package io.agodadev.kraftdetekt

import io.gitlab.arturbosch.detekt.api.CodeSmell
import io.gitlab.arturbosch.detekt.api.Config
import io.gitlab.arturbosch.detekt.api.Debt
import io.gitlab.arturbosch.detekt.api.Entity
import io.gitlab.arturbosch.detekt.api.Issue
import io.gitlab.arturbosch.detekt.api.Rule
import io.gitlab.arturbosch.detekt.api.Severity
import org.jetbrains.kotlin.com.intellij.psi.util.PsiTreeUtil
import org.jetbrains.kotlin.lexer.KtTokens
import org.jetbrains.kotlin.psi.KtBlockExpression
import org.jetbrains.kotlin.psi.KtCallExpression
import org.jetbrains.kotlin.psi.KtDotQualifiedExpression
import org.jetbrains.kotlin.psi.KtExpression
import org.jetbrains.kotlin.psi.KtNameReferenceExpression
import org.jetbrains.kotlin.psi.KtNamedFunction
import org.jetbrains.kotlin.psi.KtReturnExpression
import org.jetbrains.kotlin.psi.KtThisExpression
import org.jetbrains.kotlin.psi.psiUtil.collectDescendantsOfType

class TrivialForwardingHelper(config: Config) : Rule(config) {
    override val issue = Issue(
        javaClass.simpleName,
        Severity.Style,
        "Call the target directly instead of a private helper that only forwards its parameters.",
        Debt.FIVE_MINS,
    )

    override fun visitNamedFunction(function: KtNamedFunction) {
        super.visitNamedFunction(function)
        val name = function.name ?: return
        if (!function.hasModifier(KtTokens.PRIVATE_KEYWORD) || function.hasExcludedShape()) return

        val parameters = function.valueParameters
        if (parameters.isEmpty() || parameters.any { it.hasDefaultValue() || it.isVarArg }) return
        val parameterNames = parameters.map { it.name ?: return }

        val call = function.forwardedExpression() ?: return
        val callee = call.callee() ?: return
        if (callee == name && (call.receiver == null || call.receiver is KtThisExpression)) return
        val arguments = call.call.valueArguments
        if (call.call.typeArguments.isNotEmpty() || arguments.size != parameters.size) return
        val forwarded = arguments.map { argument ->
            if (argument.isNamed() || argument.getSpreadElement() != null) return
            (argument.getArgumentExpression() as? KtNameReferenceExpression)?.getReferencedName()
        }
        if (forwarded != parameterNames) return
        if (call.receiverNames()?.none { it in parameterNames } != true) return

        val references = function.containingKtFile.collectDescendantsOfType<KtNameReferenceExpression>()
            .count { it.getReferencedName() == name && !PsiTreeUtil.isAncestor(function, it, true) }
        if (references > 1) return

        report(
            CodeSmell(
                issue,
                Entity.from(function),
                "'$name' only forwards its parameters to '$callee'; call '$callee' directly.",
            ),
        )
    }

    private fun KtNamedFunction.hasExcludedShape(): Boolean =
        typeParameters.isNotEmpty() ||
            receiverTypeReference != null ||
            annotationEntries.isNotEmpty() ||
            EXCLUDED_MODIFIERS.any { hasModifier(it) }

    private fun KtNamedFunction.forwardedExpression(): Forwarded? {
        val body = bodyExpression ?: return null
        val expression = if (body is KtBlockExpression) {
            val statement = body.statements.singleOrNull() as? KtReturnExpression ?: return null
            if (statement.getLabelName() != null) return null
            statement.returnedExpression
        } else {
            body
        }
        return when (expression) {
            is KtCallExpression -> Forwarded(expression, null)
            is KtDotQualifiedExpression ->
                (expression.selectorExpression as? KtCallExpression)?.let { Forwarded(it, expression.receiverExpression) }
            else -> null
        }
    }

    private class Forwarded(val call: KtCallExpression, val receiver: KtExpression?) {
        fun callee(): String? = (call.calleeExpression as? KtNameReferenceExpression)?.getReferencedName()

        /** Simple names used by the receiver, or null when the receiver is more than a plain name chain. */
        fun receiverNames(): List<String>? = when (receiver) {
            null -> emptyList()
            else -> receiver.names()
        }

        private fun KtExpression.names(): List<String>? = when (this) {
            is KtThisExpression -> emptyList()
            is KtNameReferenceExpression -> listOf(getReferencedName())
            is KtDotQualifiedExpression -> {
                val selector = selectorExpression as? KtNameReferenceExpression
                val left = receiverExpression.names()
                if (selector == null || left == null) null else left + selector.getReferencedName()
            }
            else -> null
        }
    }

    private companion object {
        val EXCLUDED_MODIFIERS = listOf(
            KtTokens.OVERRIDE_KEYWORD,
            KtTokens.OPERATOR_KEYWORD,
            KtTokens.INLINE_KEYWORD,
            KtTokens.SUSPEND_KEYWORD,
            KtTokens.INFIX_KEYWORD,
            KtTokens.TAILREC_KEYWORD,
            KtTokens.EXTERNAL_KEYWORD,
            KtTokens.ABSTRACT_KEYWORD,
        )
    }
}
