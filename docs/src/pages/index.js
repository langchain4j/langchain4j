import clsx from 'clsx';
import Link from '@docusaurus/Link';
import useDocusaurusContext from '@docusaurus/useDocusaurusContext';
import Layout from '@theme/Layout';
import CodeBlock from '@theme/CodeBlock';
import HomepageFeatures from '@site/src/components/HomepageFeatures';

import Heading from '@theme/Heading';
import styles from './index.module.css';

const heroCode = `interface Assistant {

    @SystemMessage("You are a friendly support agent of an online shop.")
    String chat(String userMessage);
}

class OrderTools {

    @Tool("Returns the delivery status of an order")
    String getOrderStatus(String orderId) {
        return "Order " + orderId + ": shipped, arrives tomorrow";
    }
}

ChatModel model = OpenAiChatModel.builder()
        .apiKey(System.getenv("OPENAI_API_KEY"))
        .modelName("gpt-6-luna")
        .reasoningEffort("none")
        .build();

Assistant assistant = AiServices.builder(Assistant.class)
        .chatModel(model)
        .tools(new OrderTools())
        .build();

String answer = assistant.chat("Where is my order 12345?");
// Your order 12345 has shipped and is expected to arrive tomorrow.`;

function HomepageHeader() {
    const {siteConfig} = useDocusaurusContext();
    return (<header className={clsx('hero hero--primary', styles.heroBanner)}>
        <div className="container">
            <div className="row">
                <div className={clsx('col col--5', styles.heroText)}>
                    <img src="img/langchain4j-logo-256.png" alt="LangChain4j logo: a parrot with a cup of coffee" className={styles.logo}/>
                    <Heading as="h1" className="hero__title">
                        {siteConfig.title}
                    </Heading>
                    <p className="hero__subtitle">{siteConfig.tagline}</p>
                    <p className={styles.heroDescription}>
                        An open-source Java library with one API for 20+ LLM providers and 40+ vector stores,
                        and building blocks for AI Services, tools, MCP, RAG and agents.
                        Use it in plain Java, Quarkus, Spring Boot, Helidon or Micronaut.
                    </p>
                    <div className={styles.buttons}>
                        <Link
                            className="button button--secondary button--lg"
                            to="/get-started">
                            Get started
                        </Link>
                        <Link
                            className="button button--outline button--secondary button--lg"
                            to="/intro">
                            Introduction
                        </Link>
                    </div>
                    <p className={styles.heroProof}>
                        Quarkus, Helidon, Micronaut, Apache Camel, Camunda, Kestra and
                        WildFly <Link to="https://github.com/langchain4j/langchain4j#built-on-langchain4j">build on LangChain4j</Link>.{' '}
                        <Link to="https://github.com/langchain4j/langchain4j/releases">A new release about every three weeks</Link>.
                    </p>
                    <p className={styles.heroBadges}>
                        <a href="https://github.com/langchain4j/langchain4j/stargazers">
                            <img src="https://img.shields.io/github/stars/langchain4j/langchain4j?style=flat&label=GitHub%20stars" alt="GitHub stars"/>
                        </a>
                        <a href="https://github.com/langchain4j/langchain4j/graphs/contributors">
                            <img src="https://img.shields.io/github/contributors/langchain4j/langchain4j?style=flat&label=contributors" alt="Contributors"/>
                        </a>
                    </p>
                </div>
                <div className={clsx('col col--7', styles.heroCode)}>
                    <CodeBlock language="java">{heroCode}</CodeBlock>
                </div>
            </div>
        </div>
    </header>);
}

export default function Home() {
    const {siteConfig} = useDocusaurusContext();
    return (<Layout
        title="Java library for LLM-powered applications and agents"
        description="LangChain4j is an open-source Java library for building applications and agents with large language models: AI Services, tools, MCP, RAG, agents and 20+ LLM providers.">
        <HomepageHeader/>
        <main>
            <HomepageFeatures/>
        </main>
    </Layout>);
}
