package io.cloudweave.model;

import io.cloudweave.catalog.*;
import io.cloudweave.common.Fault;
import io.cloudweave.identity.Actor;
import io.cloudweave.runtime.Execution;

import org.springframework.ai.chat.messages.AssistantMessage;
import org.springframework.ai.tool.ToolCallback;
import org.springframework.stereotype.Service;

import java.util.List;
import java.util.function.Consumer;

@Service
public class ChatGateway implements ReleaseCheck {
    private final ModelDirectory directory;

    ChatGateway(ModelDirectory directory) {
        this.directory = directory;
    }

    @Override
    public void validate(Actor actor, AgentSpec spec) {
        resolve(actor, spec, spec.modelRef());
    }

    public ModelDirectory.Target resolve(Actor actor, AgentSpec spec, String ref) {
        var target = directory.target(actor, ref, ModelProfile.Kind.CHAT);
        if (spec.usesTools() && !target.profile().tools()) throw Fault.invalid("所选对话模型未声明工具能力");
        return target;
    }

    public String stream(Execution e, Consumer<String> delta) {
        return resolve(e.actor, e.spec, e.spec.modelRef()).client().stream(e.messages, delta);
    }

    public AssistantMessage decide(Execution e, List<ToolCallback> tools) {
        return resolve(e.actor, e.spec, e.spec.modelRef()).client().decide(e.messages, tools);
    }
}
