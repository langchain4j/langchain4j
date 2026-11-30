import clsx from 'clsx';
import Link from '@docusaurus/Link';
import Heading from '@theme/Heading';
import styles from './styles.module.css';

const BuildingBlocks = [
    {
        title: 'AI Services',
        to: '/tutorials/ai-services',
        description: 'Declare a Java interface and LangChain4j implements it. Get answers as text, as your own classes and records, or as a stream.',
    },
    {
        title: 'Tools and MCP',
        to: '/tutorials/tools',
        description: 'Let the model call your Java methods and the tools of Model Context Protocol (MCP) servers.',
    },
    {
        title: 'RAG',
        to: '/tutorials/rag',
        description: 'Answer questions from your own documents: load, split, embed and retrieve them, from a few lines to a fully customized pipeline.',
    },
    {
        title: 'Agents',
        to: '/tutorials/agents',
        description: 'Combine agents in workflows or under a supervisor, add human-in-the-loop steps, and suspend and resume long runs.',
    },
    {
        title: 'Guardrails and structured outputs',
        to: '/tutorials/guardrails',
        description: 'Check what goes into the model and what comes out, and turn answers into Java objects.',
    },
    {
        title: 'Observability and testing',
        to: '/tutorials/observability',
        description: 'Observe model calls, tools and RAG with listeners and Micrometer metrics, and test your AI code with mock models and model-based checks.',
    },
];

const Highlights = [
    {
        title: 'One API, many providers',
        Svg: require('@site/static/img/icon-providers.svg').default,
        to: '/integrations/language-models/',
        description: (
            <>
                20+ LLM providers and 40+ embedding (vector) stores behind one API, from cloud models to models that run on your own machine.
                Switch between them without rewriting your code.
            </>
        ),
    },
    {
        title: 'Made for Java',
        Svg: require('@site/static/img/icon-java.svg').default,
        to: '/intro',
        description: (
            <>
                Interfaces, annotations, POJOs and records instead of glue code.
                Use it in plain Java, or with Quarkus, Spring Boot, Helidon, Micronaut or Jakarta EE.
            </>
        ),
    },
    {
        title: 'From a first call to production',
        Svg: require('@site/static/img/icon-production.svg').default,
        to: '/get-started',
        description: (
            <>
                Start with a few lines of code. Add chat memory, tools, RAG, agents, guardrails, observability and tests when you need them.
            </>
        ),
    },
];

function BuildingBlock({title, to, description}) {
    return (
        <div className={clsx('col col--4', styles.featureCard)}>
            <Link to={to} className={clsx('card shadow--md', styles.cardLink)}>
                <div className="card__body">
                    <Heading as="h3">{title}</Heading>
                    <p className="margin-bottom--none">{description}</p>
                </div>
            </Link>
        </div>
    );
}

function Highlight({Svg, title, to, description}) {
    return (
        <div className={clsx('col col--4', styles.featureCard)}>
            <Link to={to} className={clsx('card shadow--md', styles.cardLink)}>
                <div className="card__body text--center">
                    <Svg className={styles.featureSvg} aria-hidden="true"/>
                    <Heading as="h3" className="margin-top--sm">{title}</Heading>
                    <p className="margin-top--sm margin-bottom--none">{description}</p>
                </div>
            </Link>
        </div>
    );
}

export default function HomepageFeatures() {
    return (
        <>
            <section className={clsx(styles.features, 'padding-vert--xl')}>
                <div className="container">
                    <Heading as="h2" className="text--center margin-bottom--lg">Building blocks</Heading>
                    <div className="row">
                        {BuildingBlocks.map((props, idx) => (
                            <BuildingBlock key={idx} {...props} />
                        ))}
                    </div>
                </div>
            </section>
            <section className={clsx(styles.features, 'padding-bottom--xl')}>
                <div className="container">
                    <div className="row">
                        {Highlights.map((props, idx) => (
                            <Highlight key={idx} {...props} />
                        ))}
                    </div>
                </div>
            </section>
        </>
    );
}
