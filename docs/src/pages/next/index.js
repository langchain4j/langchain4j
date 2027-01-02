import React from 'react';
import Head from '@docusaurus/Head';
import {Redirect} from '@docusaurus/router';
import useBaseUrl from '@docusaurus/useBaseUrl';

export default function NextDocs() {
    const intro = useBaseUrl('/next/intro/');
    return (
        <>
            <Head>
                <meta httpEquiv="refresh" content={`0; url=${intro}`} />
                <meta name="robots" content="noindex, nofollow" />
            </Head>
            <Redirect to={intro} />
        </>
    );
}
