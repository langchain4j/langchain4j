import React from 'react';
import clsx from 'clsx';
import Link from '@docusaurus/Link';
import {PageMetadata} from '@docusaurus/theme-common';
import Heading from '@theme/Heading';

// the search box in the navbar (docusaurus-lunr-search) has this id
function focusSearchBox() {
    document.getElementById('search_input_react')?.focus();
}

export default function NotFoundContent({className}) {
    return (
        <>
            <PageMetadata title="Page Not Found"/>
            <main className={clsx('container margin-vert--xl', className)}>
                <div className="row">
                    <div className="col col--6 col--offset-3">
                        <Heading as="h1" className="hero__title">
                            Page Not Found
                        </Heading>
                        <p>
                            Sorry, this page does not exist. It may have moved to a new address.
                            These pages can help you find what you are looking for:
                        </p>
                        <ul>
                            <li>
                                <Link to="/get-started">Get Started</Link>: add LangChain4j to a Java project
                                and build your first AI Service.
                            </li>
                            <li>
                                <Link to="/">Documentation home</Link>: an overview of what LangChain4j offers.
                            </li>
                            <li>
                                <button type="button" className="clean-btn"
                                        style={{color: 'var(--ifm-link-color)', fontSize: 'inherit'}}
                                        onClick={focusSearchBox}>
                                    Search the documentation
                                </button>
                                : use the search box at the top of the page (Ctrl+K, or ⌘+K on a Mac).
                            </li>
                            <li>
                                <Link href="https://chat.langchain4j.dev/">Ask the documentation chatbot</Link>:
                                ask your question in plain words.
                            </li>
                        </ul>
                        <p>
                            If a link on this site brought you here,
                            please <Link href="https://github.com/langchain4j/langchain4j/issues/new/choose">tell
                            us on GitHub</Link>.
                        </p>
                    </div>
                </div>
            </main>
        </>
    );
}
