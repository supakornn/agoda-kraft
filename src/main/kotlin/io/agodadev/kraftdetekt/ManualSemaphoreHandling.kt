package io.agodadev.kraftdetekt

import io.gitlab.arturbosch.detekt.api.CodeSmell
import io.gitlab.arturbosch.detekt.api.Config
import io.gitlab.arturbosch.detekt.api.Debt
import io.gitlab.arturbosch.detekt.api.Entity
import io.gitlab.arturbosch.detekt.api.Issue
import io.gitlab.arturbosch.detekt.api.Rule
import io.gitlab.arturbosch.detekt.api.Severity
import io.gitlab.arturbosch.detekt.api.internal.RequiresTypeResolution
import org.jetbrains.kotlin.descriptors.DeclarationDescriptor
import org.jetbrains.kotlin.descriptors.ReceiverParameterDescriptor
import org.jetbrains.kotlin.psi.KtBlockExpression
import org.jetbrains.kotlin.psi.KtCallExpression
import org.jetbrains.kotlin.psi.KtDotQualifiedExpression
import org.jetbrains.kotlin.psi.KtExpression
import org.jetbrains.kotlin.psi.KtNameReferenceExpression
import org.jetbrains.kotlin.psi.KtQualifiedExpression
import org.jetbrains.kotlin.psi.KtThisExpression
import org.jetbrains.kotlin.psi.KtTryExpression
import org.jetbrains.kotlin.resolve.BindingContext
import org.jetbrains.kotlin.resolve.calls.util.getResolvedCall
import org.jetbrains.kotlin.resolve.descriptorUtil.fqNameSafe
import org.jetbrains.kotlin.resolve.scopes.receivers.ExpressionReceiver
import org.jetbrains.kotlin.resolve.scopes.receivers.ImplicitReceiver
import org.jetbrains.kotlin.resolve.scopes.receivers.ReceiverValue

@RequiresTypeResolution
class ManualSemaphoreHandling(config: Config) : Rule(config) {
    override val issue = Issue(
        javaClass.simpleName,
        Severity.Style,
        "Use withPermit instead of Semaphore.acquire() with a try/finally release().",
        Debt.FIVE_MINS,
    )

    override fun visitCallExpression(expression: KtCallExpression) {
        super.visitCallExpression(expression)
        if (expression.resolvedName() != ACQUIRE) return

        val statement: KtExpression = (expression.parent as? KtQualifiedExpression)
            ?.takeIf { it.selectorExpression == expression } ?: expression
        val block = statement.parent as? KtBlockExpression ?: return
        val receiver = expression.receiverKey() ?: return

        val statements = block.statements
        val releasedInFinally = statements.drop(statements.indexOf(statement) + 1)
            .filterIsInstance<KtTryExpression>()
            .any { it.releases(receiver) }
        if (!releasedInFinally) return

        report(CodeSmell(issue, Entity.from(expression), "Use withPermit instead of acquire() and a manual release() in finally."))
    }

    private fun KtTryExpression.releases(receiver: List<DeclarationDescriptor>?): Boolean =
        finallyBlock?.finalExpression?.statements.orEmpty().any { statement ->
            val call = statement.asCall()
            call != null && call.resolvedName() == RELEASE && call.receiverKey() == receiver
        }

    private fun KtExpression.asCall(): KtCallExpression? = when (this) {
        is KtCallExpression -> this
        is KtQualifiedExpression -> selectorExpression as? KtCallExpression
        else -> null
    }

    private fun KtCallExpression.resolvedName(): String? =
        getResolvedCall(bindingContext)?.resultingDescriptor?.fqNameSafe?.asString()

    /**
     * Identifies the semaphore a call is made on from what the compiler resolved: the descriptor of the receiver
     * it is read through (a class or lambda for an implicit receiver or `this`) followed by the properties it is
     * read through. Returns `null` when the identity cannot be established, such as for receivers that involve
     * calls, so such pairs are skipped rather than guessed.
     */
    private fun KtCallExpression.receiverKey(): List<DeclarationDescriptor>? {
        val resolved = getResolvedCall(bindingContext) ?: return null
        return (resolved.dispatchReceiver ?: resolved.extensionReceiver)?.key()
    }

    private fun ReceiverValue.key(): List<DeclarationDescriptor>? = when (this) {
        is ImplicitReceiver -> listOf(declarationDescriptor)
        is ExpressionReceiver -> expression.key()
        else -> null
    }

    private fun KtExpression.key(): List<DeclarationDescriptor>? = when (this) {
        is KtThisExpression -> bindingContext[BindingContext.REFERENCE_TARGET, instanceReference]
            ?.let { target -> listOf((target as? ReceiverParameterDescriptor)?.containingDeclaration ?: target) }
        is KtNameReferenceExpression -> propertyKey()
        is KtDotQualifiedExpression -> (selectorExpression as? KtNameReferenceExpression)?.propertyKey()
        else -> null
    }

    private fun KtNameReferenceExpression.propertyKey(): List<DeclarationDescriptor>? {
        val resolved = getResolvedCall(bindingContext) ?: return null
        val owner = resolved.dispatchReceiver ?: resolved.extensionReceiver
        val ownerKey = if (owner == null) emptyList() else owner.key() ?: return null
        return ownerKey + resolved.resultingDescriptor
    }

    private companion object {
        const val ACQUIRE = "kotlinx.coroutines.sync.Semaphore.acquire"
        const val RELEASE = "kotlinx.coroutines.sync.Semaphore.release"
    }
}
