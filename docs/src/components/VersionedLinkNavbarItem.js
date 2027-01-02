import React from 'react';
import { useDocsVersionCandidates } from '@docusaurus/plugin-content-docs/client';
import DefaultNavbarItem from '@theme/NavbarItem/DefaultNavbarItem';

// A navbar link to a docs path that keeps the docs version the reader is in (or chose last), as `doc` items do.
// It is for paths that are not a single page, such as the category pages. `to` is the path in the latest release.
export default function VersionedLinkNavbarItem({ to, ...props }) {
    const [version] = useDocsVersionCandidates();
    return <DefaultNavbarItem {...props} to={`${version.path.replace(/\/$/, '')}${to}`} />;
}
