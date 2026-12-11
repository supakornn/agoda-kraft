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
     * Identifies the semaphore a call is made on as the chain of properties it is read through, or an empty
     * list for an implicit receiver. Receivers that involve calls or anything else unstable yield `null`.
     */
    private fun KtCallExpression.receiverKey(): List<DeclarationDescriptor>? {
        val qualified = parent as? KtQualifiedExpression
        val receiver = qualified?.takeIf { it.selectorExpression == this }?.receiverExpression ?: return emptyList()
        return receiver.propertyChain()
    }

    private fun KtExpression.propertyChain(): List<DeclarationDescriptor>? = when (this) {
        is KtThisExpression -> emptyList()
        is KtNameReferenceExpression -> bindingContext[BindingContext.REFERENCE_TARGET, this]?.let(::listOf)
        is KtDotQualifiedExpression -> {
            val head = receiverExpression.propertyChain()
            val tail = (selectorExpression as? KtNameReferenceExpression)?.propertyChain()
            if (head == null || tail == null) null else head + tail
        }
        else -> null
    }

    private companion object {
        const val ACQUIRE = "kotlinx.coroutines.sync.Semaphore.acquire"
        const val RELEASE = "kotlinx.coroutines.sync.Semaphore.release"
    }
}
