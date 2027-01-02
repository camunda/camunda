/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */

import { FC } from "react";
import { Pencil, Trash2 } from "@camunda/design-system/icons";
import { useNavigate } from "react-router-dom";
import { useQuery } from "@tanstack/react-query";
import useTranslate from "src/utility/localization";
import { useClampPageNumber, usePagination } from "src/utility/api";
import { tenantQueries } from "src/utility/api/tenants/queries";
import Page, { PageHeader } from "src/components/layoutV2/Page";
import EntityList from "src/components/entityListV2";
import { TranslatedErrorInlineNotification } from "src/components/notificationsV2/InlineNotification";
import useModal, { useEntityModal } from "src/components/modalV2/useModal";
import AddModal from "src/pages/tenants/modalsV2/AddModal";
import EditModal from "src/pages/tenants/modalsV2/EditModal";
import DeleteModal from "src/pages/tenants/modalsV2/DeleteModal";
import PageEmptyState from "src/components/layoutV2/PageEmptyState";
import { useListPollingReload } from "src/utility/hooks/useListPollingReload";
import { isDefaultTenant } from "src/pages/tenants/defaultTenant";
import type { Tenant } from "@camunda/camunda-api-zod-schemas/8.10";

type ListProps = {
  isOIDC: boolean;
};

const List: FC<ListProps> = ({ isOIDC }) => {
  const { t } = useTranslate("tenants");
  const navigate = useNavigate();
  const noop = () => {};

  const { pageParams, page, search, ...paginationCallbacks } = usePagination();
  const {
    data: tenantSearchResults,
    isLoading: loading,
    isSuccess: success,
    isPlaceholderData,
    refetch: reload,
    isFetching,
  } = useQuery({
    ...tenantQueries.search(pageParams),
    select: (data) => ({
      ...data,
      items: data.items.map((tenant) => ({ ...tenant, id: tenant.tenantId })),
    }),
  });

  const { startPolling } = useListPollingReload(
    reload,
    tenantSearchResults?.items ?? [],
    "tenantId",
    tenantSearchResults?.page?.totalItems,
  );

  const [addTenant, addTenantModal] = useModal(
    AddModal,
    () => startPolling(1),
    {
      isOIDC,
    },
  );
  const [editTenant, editTenantModal] = useEntityModal(EditModal, noop);
  const [deleteTenant, deleteTenantModal] = useEntityModal(DeleteModal, () =>
    startPolling(-1),
  );

  const showDetails = ({ tenantId }: Tenant) => navigate(`${tenantId}`);

  useClampPageNumber(
    page,
    paginationCallbacks.setPageNumber,
    tenantSearchResults?.page?.totalItems,
    isFetching,
  );

  const shouldShowEmptyState =
    success &&
    !isPlaceholderData &&
    !search &&
    !tenantSearchResults?.page?.totalItems;

  const pageHeader = (
    <PageHeader
      title={t("tenants")}
      linkText={t("tenants").toLowerCase()}
      docsLinkPath="/components/admin/tenant/"
      shouldShowDocumentationLink={!shouldShowEmptyState}
    />
  );

  if (shouldShowEmptyState) {
    return (
      <Page>
        {pageHeader}
        <PageEmptyState
          resourceTypeTranslationKey={"tenant"}
          docsLinkPath="/components/admin/tenant/"
          handleClick={addTenant}
        />
        {addTenantModal}
      </Page>
    );
  }

  return (
    <Page>
      {pageHeader}
      <EntityList
        data={tenantSearchResults == null ? [] : tenantSearchResults.items}
        headers={[
          { header: t("tenantId"), key: "tenantId", isSortable: true },
          { header: t("name"), key: "name", isSortable: true },
        ]}
        onEntityClick={showDetails}
        addEntityLabel={t("createTenant")}
        onAddEntity={addTenant}
        loading={
          loading ||
          (isPlaceholderData && !tenantSearchResults?.page?.totalItems)
        }
        menuItems={[
          {
            label: t("edit"),
            icon: Pencil,
            onClick: editTenant,
            disabled: (tenant) => isDefaultTenant(tenant.tenantId),
          },
          {
            label: t("delete"),
            icon: Trash2,
            isDangerous: true,
            disabled: (tenant) => isDefaultTenant(tenant.tenantId),
            onClick: (tenant) =>
              deleteTenant({
                tenantId: tenant.tenantId,
                name: tenant.name,
                description: tenant.description,
              }),
          },
        ]}
        searchPlaceholder={t("searchByTenantId")}
        searchKey="tenantId"
        page={{ ...page, ...tenantSearchResults?.page }}
        {...paginationCallbacks}
      />
      {!loading && !success && (
        <TranslatedErrorInlineNotification
          title={t("tenantsListCouldNotLoad")}
          actionButton={{
            label: t("retry"),
            onClick: () => {
              void reload();
            },
          }}
        />
      )}
      {addTenantModal}
      {editTenantModal}
      {deleteTenantModal}
    </Page>
  );
};

export default List;
